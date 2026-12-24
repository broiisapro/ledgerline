package dev.ledgerline.api.seed;

import static dev.ledgerline.db.jooq.Tables.API_KEYS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.auth.ApiKeyService;
import dev.ledgerline.api.auth.IssuedApiKey;
import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

/** The keys of the seed carry a high request limit; every other key keeps the default. */
class SeedKeyLimitIT extends PostgresIT {

    @Autowired
    private DSLContext dsl;
    @Autowired
    private MerchantProvisioner provisioner;
    @Autowired
    private ApiKeyService apiKeys;
    @Autowired
    private ObjectMapper mapper;

    @Test
    void aProvisionedMerchantsKeyHasTheHighLimit() {
        DemoSeed.Provisioned provisioned = seed().provision();

        assertEquals(DemoSeed.REQUESTS_PER_SECOND, limitOf(provisioned.authorization()));
    }

    @Test
    void theLoadTestKeyHasTheHighLimit() {
        assertEquals(DemoSeed.REQUESTS_PER_SECOND, limitOf(seed().provisionLoadMerchant()));
    }

    @Test
    void anOrdinaryKeyKeepsTheDefault() {
        MerchantId merchant = provisioner.create("Ordinary", uniqueEmail(), "ordinary-password",
                List.of(CurrencyCode.CAD));
        IssuedApiKey key = apiKeys.issue(merchant, "ordinary key");

        assertNull(limitOf("Bearer " + key.secret()));
    }

    private DemoSeed seed() {
        SeedProperties properties = new SeedProperties("provision", uniqueEmail(), null, null, null, null,
                null, null, null, null, null, null, null, null);
        return new DemoSeed(properties, new SeedApi(properties, mapper), dsl, provisioner, apiKeys);
    }

    private Integer limitOf(String authorization) {
        String secret = authorization.substring("Bearer ".length());
        // each merchant here has exactly one key
        MerchantId merchant = apiKeys.authenticate(secret).orElseThrow().merchantId();
        return dsl.select(API_KEYS.RATE_LIMIT_PER_SECOND).from(API_KEYS)
                .where(API_KEYS.MERCHANT_ID.eq(merchant.value()))
                .fetchOne(API_KEYS.RATE_LIMIT_PER_SECOND);
    }

    private static String uniqueEmail() {
        return "seed-" + UUID.randomUUID() + "@ledgerline.test";
    }
}
