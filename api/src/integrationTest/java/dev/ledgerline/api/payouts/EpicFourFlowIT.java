package dev.ledgerline.api.payouts;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.idempotency.MutableClock;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.processor.events.ProcessorEventConsumer;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostingRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The end-to-end flow of Epic 04 (issue #94): confirm → partial refund → payout → dispute won,
 * with the trial balance asserted zero per currency and layer after every step. The merchant's
 * available balance is funded with a manual POSTED opening entry, because a capture and a refund
 * stay PENDING until Epic 05's settlement file confirms them.
 *
 * <p>The simulator draws the dispute outcome (won or lost) per charge, so the test keeps confirming
 * until one dispute is won; every intermediate payment is left in the books and must balance too.
 */
@AutoConfigureMockMvc
class EpicFourFlowIT extends PostgresIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock epicClock() {
            return new MutableClock(Instant.parse("2026-10-17T12:00:00Z"), ZoneOffset.UTC);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private ProcessorEventConsumer consumer;

    @Autowired
    private MutableClock clock;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
    }

    @Test
    void confirmRefundPayoutAndAWonDisputeKeepTheTrialBalanceZero() throws Exception {
        seedAvailableFunds(100_000);
        assertBalanced("after the funding entry");

        // confirm a 5000 CAD charge with the dispute card: succeeded, PENDING capture entry
        String intentId = confirmedIntent("pm_test_dispute", 5_000);
        assertEquals("succeeded", intentState(intentId));
        assertBalanced("after the confirm");

        // a partial refund: PENDING ledger entry, intent partially_refunded, refund succeeded (K38)
        postRefund(intentId, 2_000)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("succeeded"))
                .andExpect(jsonPath("$.amount_minor").value(2_000));
        assertEquals("partially_refunded", intentState(intentId));
        assertBalanced("after the partial refund");

        // the simulator draws the dispute outcome per charge, so confirm a few more disputed
        // charges before any dispute resolves; every confirm happens while the accounts are clean
        List<String> disputedIntents = new java.util.ArrayList<>();
        disputedIntents.add(intentId);
        for (int attempt = 0; attempt < 7; attempt++) {
            disputedIntents.add(confirmedIntent("pm_test_dispute", 5_000 + attempt));
        }
        assertBalanced("after the extra confirmed charges");

        // the payout pays out the funded, still-available balance; the rail resolves it on the feed
        MvcResult payout = postPayout()
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("in_transit"))
                .andExpect(jsonPath("$.amount_minor").value(100_000))
                .andReturn();
        String payoutId = Json.id(payout.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertNotNull(payoutId);
        clock.advance(Duration.ofSeconds(10));
        await().atMost(30, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> {
                    consumer.pollOnce();
                    return "paid".equals(payoutStatus(payoutId));
                });
        assertBalanced("after the payout");

        // the disputes resolve on the same feed once the clock passes their resolve delay
        clock.advance(Duration.ofSeconds(20));
        await().atMost(30, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> {
                    consumer.pollOnce();
                    return disputedIntents.stream().allMatch(intent -> resolvedDisputeOf(intent) != null);
                });
        assertBalanced("after the dispute resolutions");

        long won = disputedIntents.stream().filter(intent -> "won".equals(resolvedDisputeOf(intent))).count();
        assertTrue(won >= 1, "at least one dispute must be won (8 fair draws): " + won);
        assertEquals(won, count("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'DISPUTE_REVERSAL'", merchant.merchantId().value()),
                "one reversal entry per won dispute");
        for (String intent : disputedIntents) {
            if ("won".equals(resolvedDisputeOf(intent))) {
                // the amount is reversed, the fee stays, and the intent returns to its prior state
                // (the first intent was partially refunded before its dispute)
                assertEquals(intent.equals(intentId) ? "partially_refunded" : "succeeded", intentState(intent));
            } else {
                assertEquals("dispute_lost", intentState(intent));
            }
        }
        assertBalanced("after the won disputes");

        // the whole flow's ledger: the capture, the refund and the payout all produced entries
        assertTrue(count("select count(*) from journal_entries where merchant_id = ? and type = 'PAYMENT_CAPTURE'",
                merchant.merchantId().value()) >= 1, "the captures are in the journal");
        assertTrue(count("select count(*) from journal_entries where merchant_id = ? and type = 'REFUND'",
                merchant.merchantId().value()) >= 1, "the refund is in the journal");
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? and type = 'PAYOUT'",
                merchant.merchantId().value()), "one payout entry");
    }

    private void seedAvailableFunds(long amountMinor) {
        Account balance = account("merchant_balance");
        Account equity = account("platform_equity");
        var result = ledgers.engineForMerchant(merchant.merchantId()).postWithoutFundsGuard(
                new EntryRequest(EntryType.OPENING, "manual settlement-independent funding",
                        List.of(new PostingRequest(equity.id(), amountMinor, CurrencyCode.CAD, Layer.POSTED),
                                new PostingRequest(balance.id(), -amountMinor, CurrencyCode.CAD, Layer.POSTED))));
        assertTrue(result instanceof dev.ledgerline.core.PostResult.Posted, "the funding entry must post");
    }

    private String confirmedIntent(String paymentMethod, long amountMinor) throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"CAD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String intentId = Json.id(created.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertNotNull(intentId);
        mockMvc.perform(post("/v1/payment_intents/" + intentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"" + paymentMethod + "\"}"))
                .andExpect(status().isOk());
        return intentId;
    }

    private org.springframework.test.web.servlet.ResultActions postRefund(String intentId, long amountMinor)
            throws Exception {
        return mockMvc.perform(post("/v1/refunds")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":" + amountMinor
                        + ",\"reason\":\"requested_by_customer\"}"));
    }

    private org.springframework.test.web.servlet.ResultActions postPayout() throws Exception {
        return mockMvc.perform(post("/v1/payouts")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"currency\":\"CAD\"}"));
    }

    private void assertBalanced(String step) {
        assertTrue(ledgers.forMerchant(merchant.merchantId()).trialBalance(Optional.empty()).balanced(),
                "every currency and layer nets to zero " + step);
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());
    }

    private String intentState(String intentId) {
        return jdbc.queryForObject("select status from payment_intents where id = ?", String.class, intentId);
    }

    private String payoutStatus(String payoutId) {
        return jdbc.queryForObject("select status from payouts where id = ?", String.class, payoutId);
    }

    private String resolvedDisputeOf(String intentId) {
        List<String> statuses = jdbc.queryForList("select status from disputes where payment_intent_id = ? "
                + "and status in ('won', 'lost')", String.class, intentId);
        return statuses.isEmpty() ? null : statuses.getFirst();
    }

    private Account account(String code) {
        return accounts.findByCode(merchant.merchantId(), code, CurrencyCode.CAD)
                .orElseThrow(() -> new IllegalStateException("no " + code + " account"));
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
