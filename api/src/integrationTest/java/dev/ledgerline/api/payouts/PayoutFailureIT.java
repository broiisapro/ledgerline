package dev.ledgerline.api.payouts;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostingRequest;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The failing payout (FR-1.16, decision K31): the rail rejects it, the {@code payout.failed} event
 * releases the hold only, the merchant's available balance is restored, and no payout entry is
 * posted. The simulator is configured to fail every payout of this context, and the zero payout
 * delay makes the terminal event visible immediately.
 */
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        // the base class's properties, repeated because this annotation replaces it
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false",
        "processor-sim.injection.payout-failure-rate=1.0",
})
class PayoutFailureIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
        Account source = account("reserve", AccountType.ASSET);
        Account balance = account(Payouts.MERCHANT_BALANCE_CODE, AccountType.LIABILITY);
        org.junit.jupiter.api.Assertions.assertTrue(
                ledgers.forMerchant(merchant.merchantId()).post(new EntryRequest(EntryType.OPENING, "fund", List.of(
                        new PostingRequest(source.id(), 20_000, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(balance.id(), -20_000, CurrencyCode.CAD, Layer.POSTED))))
                        instanceof dev.ledgerline.core.PostResult.Posted,
                "test funding must post");
    }

    @Test
    void aFailedPayoutReleasesTheHoldWithoutPostingAnEntry() throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/payouts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"CAD\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("in_transit"))
                .andExpect(ContractValidation.valid())
                .andReturn();
        String payoutId = Json.id(created.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertNotNull(payoutId);

        await().atMost(30, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> "failed".equals(jdbc.queryForObject(
                        "select status from payouts where id = ?", String.class, payoutId)));

        assertEquals("released", jdbc.queryForObject(
                "select status from holds where merchant_id = ?", String.class, merchant.merchantId().value()));
        assertEquals(0, count("select count(*) from journal_entries where merchant_id = ? and type = 'PAYOUT'",
                merchant.merchantId().value()), "a failed payout posts no entry");
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? and type = 'HOLD_RELEASE'",
                merchant.merchantId().value()), "the hold release is the only entry");
        assertEquals(1, count("select count(*) from outbox_events where type = 'payout.failed' and aggregate_id = ?",
                payoutId), "one payout.failed event");

        Account balance = account(Payouts.MERCHANT_BALANCE_CODE, AccountType.LIABILITY);
        assertEquals(20_000L, ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).available(),
                "the released funds are available again");
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());

        mockMvc.perform(get("/v1/payouts/" + payoutId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("failed"))
                .andExpect(jsonPath("$.failure_code").exists())
                .andExpect(jsonPath("$.paid_at").doesNotExist())
                .andExpect(ContractValidation.valid());
    }

    private Account account(String code, AccountType type) {
        return accounts.findByCode(merchant.merchantId(), code, CurrencyCode.CAD)
                .orElseGet(() -> ledgers.forMerchant(merchant.merchantId())
                        .createAccount(new NewAccount(code, type, CurrencyCode.CAD, code)));
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    /** Minimal field reader so the test does not depend on the JSON mapper's configuration. */
    private static final class Json {

        private Json() {
        }

        static String id(String body) {
            int start = body.indexOf("\"id\":\"");
            if (start < 0) {
                return null;
            }
            int from = start + 6;
            return body.substring(from, body.indexOf('"', from));
        }
    }
}
