package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.auth.MerchantCreated;
import dev.ledgerline.api.auth.MerchantCreatedListener;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * FR-1.1: provisioning creates the merchant and its owner user and calls every
 * {@link MerchantCreatedListener} in one transaction, writing {@code default_api_version}
 * explicitly (decision K9).
 */
class MerchantProvisionerIT extends PostgresIT {

    @Autowired
    private MerchantProvisioner provisioner;

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void resetListeners() {
        RecordingListener.RECORDED.set(null);
        RecordingListener.FAIL.set(false);
    }

    @Test
    void creatingAMerchantInsertsItsUserAndRunsTheListener() {
        MerchantId merchantId = provisioner.create("Provisioned Co", uniqueEmail("provisioned"),
                "correct horse battery staple", List.of(CurrencyCode.CAD, CurrencyCode.JPY));

        Map<String, Object> merchant = jdbc.queryForMap("select name, default_api_version from merchants where id = ?",
                merchantId.value());
        assertEquals("Provisioned Co", merchant.get("name"));
        assertEquals("2027-02-01", merchant.get("default_api_version"),
                "new merchants pin LATEST explicitly (decision K9)");

        assertEquals(1, jdbc.queryForObject("select count(*) from users where merchant_id = ?",
                Integer.class, merchantId.value()));
        assertNotNull(jdbc.queryForObject("select password_hash from users where merchant_id = ?",
                String.class, merchantId.value()));

        MerchantCreated event = RecordingListener.RECORDED.get();
        assertNotNull(event, "the provisioner must call every MerchantCreatedListener bean");
        assertEquals(merchantId, event.merchantId());
        assertEquals(List.of(CurrencyCode.CAD, CurrencyCode.JPY), event.currencies());
    }

    @Test
    void aFailingListenerRollsBackTheMerchantAndItsUser() {
        RecordingListener.FAIL.set(true);
        String email = uniqueEmail("rollback");

        assertThrows(IllegalStateException.class, () -> provisioner.create("Rollback Co", email,
                "correct horse battery staple", List.of(CurrencyCode.CAD)));

        assertEquals(0, jdbc.queryForObject("select count(*) from merchants where name = ?", Integer.class,
                "Rollback Co"), "the merchant must not survive a listener failure");
        assertEquals(0, jdbc.queryForObject("select count(*) from users where email = ?", Integer.class, email),
                "the user must not survive a listener failure");
    }

    @Test
    void aMerchantWithoutACurrencyIsRejected() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> provisioner.create("No Currency", uniqueEmail("nocurrency"), "pw", List.of()));

        assertTrue(failure.getMessage().contains("currency"));
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + java.util.UUID.randomUUID() + "@ledgerline.test";
    }

    @TestConfiguration
    static class RecordingListenerConfiguration {

        @Bean
        RecordingListener recordingListener() {
            return new RecordingListener();
        }
    }

    static class RecordingListener implements MerchantCreatedListener {

        static final AtomicReference<MerchantCreated> RECORDED = new AtomicReference<>();
        static final AtomicBoolean FAIL = new AtomicBoolean();

        @Override
        public void merchantCreated(MerchantCreated event) {
            RECORDED.set(event);
            if (FAIL.get()) {
                throw new IllegalStateException("listener failure");
            }
        }
    }
}
