package dev.ledgerline.api.disputes;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.idempotency.MutableClock;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.payments.PaymentIntent;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.api.processor.events.ProcessorEventConsumer;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Disputes from the processor feed (issue #93, FR-1.16, decisions K29/K31): the forced
 * {@code DISPUTE_DEBIT} for amount plus fee, the won reversal that keeps the fee, the lost debit
 * that is permanent, the intent transitions around {@code disputed}, and the consumer driving
 * {@code dispute.opened → won|lost} from a real confirmed charge against the simulator.
 */
@AutoConfigureMockMvc
class DisputeIT extends PostgresIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock disputeClock() {
            return new MutableClock(Instant.parse("2026-10-17T12:00:00Z"), ZoneOffset.UTC);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private PaymentIntents intents;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private DisputeEventListener disputes;

    @Autowired
    private ProcessorEventConsumer consumer;

    @Autowired
    private ProcessorClient processor;

    @Autowired
    private TransactionHelper transactions;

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
    void openedDebitsTheMerchantForcedAndMovesTheIntentToDisputed() throws Exception {
        String intentId = confirmedIntent("pm_test_visa", 5_000);

        apply(opened(intentId, "dp_test_opened", 5_000));

        assertEquals("opened", disputeStatus("dp_test_opened"));
        PaymentIntent intent = intents.require(merchant.merchantId(), intentId);
        assertEquals(PiState.DISPUTED, intent.state());
        assertEquals("succeeded", intent.statusBeforeDispute());

        Map<String, Object> entry = soleEntry("DISPUTE_DEBIT");
        assertEquals(true, entry.get("forced"), "a dispute debit is a forced entry");
        assertEquals(0L, postedTotal(entry.get("id").toString()), "the entry balances");
        assertEquals(-6_500L, presentedBalance(), "the merchant owes the amount plus the 1500 fee");
        assertEquals(1_500L, feeRevenue(), "the dispute fee is revenue");
        assertEquals(1, count("select count(*) from outbox_events where type = 'dispute.opened' "
                + "and aggregate_id = ?", intentId), "the transition published dispute.opened");
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());

        // replaying the same event changes nothing
        apply(opened(intentId, "dp_test_opened", 5_000));
        assertEquals(1, count("select count(*) from disputes where merchant_id = ?", merchant.merchantId().value()));
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? and type = 'DISPUTE_DEBIT'",
                merchant.merchantId().value()));
        assertEquals(1, count("select count(*) from outbox_events where type = 'dispute.opened' "
                + "and aggregate_id = ?", intentId));
    }

    @Test
    void aWonDisputeReversesTheAmountAndKeepsTheFee() throws Exception {
        String intentId = confirmedIntent("pm_test_visa", 4_000);
        apply(opened(intentId, "dp_test_won", 4_000));

        apply(resolution("dispute.won", "dp_test_won"));

        assertEquals("won", disputeStatus("dp_test_won"));
        PaymentIntent intent = intents.require(merchant.merchantId(), intentId);
        assertEquals(PiState.SUCCEEDED, intent.state(), "a won dispute returns the intent to its prior state");
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'DISPUTE_REVERSAL'", merchant.merchantId().value()));
        assertEquals(-1_500L, presentedBalance(), "only the fee stays debited");
        assertEquals(1_500L, feeRevenue());
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());

        // replaying the resolution changes nothing
        apply(resolution("dispute.won", "dp_test_won"));
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'DISPUTE_REVERSAL'", merchant.merchantId().value()));
        assertEquals(1, count("select count(*) from outbox_events where type = 'dispute.won' "
                + "and aggregate_id = ?", intentId));
    }

    @Test
    void aLostDisputeKeepsTheDebitAndEndsTerminal() throws Exception {
        String intentId = confirmedIntent("pm_test_visa", 3_000);
        apply(opened(intentId, "dp_test_lost", 3_000));

        apply(resolution("dispute.lost", "dp_test_lost"));

        assertEquals("lost", disputeStatus("dp_test_lost"));
        assertEquals(PiState.DISPUTE_LOST, intents.require(merchant.merchantId(), intentId).state());
        assertEquals(0, count("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'DISPUTE_REVERSAL'", merchant.merchantId().value()),
                "a lost dispute posts no reversal");
        assertEquals(-4_500L, presentedBalance(), "the amount and the fee stay debited");

        apply(resolution("dispute.lost", "dp_test_lost"));
        assertEquals(-4_500L, presentedBalance());
        assertEquals(1, count("select count(*) from outbox_events where type = 'dispute.lost' "
                + "and aggregate_id = ?", intentId));
    }

    @Test
    void anOverdrawingDisputeIsFlaggedInTheTransition() throws Exception {
        String intentId = confirmedIntent("pm_test_visa", 6_000);
        // the capture is PENDING, so the forced debit takes the posted balance below zero
        apply(opened(intentId, "dp_test_overdraw", 6_000));

        String reason = jdbc.queryForObject("select reason from payment_intent_transitions "
                + "where payment_intent_id = ? and action = 'dispute_opened'", String.class, intentId);
        assertNotNull(reason);
        assertTrue(reason.contains("overdrew the merchant balance"), reason);
        assertEquals(PiState.DISPUTED, intents.require(merchant.merchantId(), intentId).state());
    }

    @Test
    void theProcessorFeedDrivesOpenedToWonAndLost() throws Exception {
        // real confirms with the dispute card; every dispute resolves to won or lost by a seeded draw
        List<ConfirmedDispute> confirmed = new ArrayList<>();
        for (int attempt = 0; attempt < 12; attempt++) {
            String intentId = confirmedIntent("pm_test_dispute", 1_000 + attempt);
            confirmed.add(new ConfirmedDispute(intentId));
        }

        // the sim clock decides when the dispute opens and resolves; the consumer applies both
        clock.advance(Duration.ofSeconds(20));
        await().atMost(30, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> {
                    consumer.pollOnce();
                    return resolvedDisputes() == confirmed.size();
                });

        long won = confirmed.stream().filter(dispute -> "won".equals(disputeStatusOf(dispute))).count();
        long lost = confirmed.size() - won;
        assertTrue(won >= 1, "at least one dispute won: " + won);
        assertTrue(lost >= 1, "at least one dispute lost: " + lost);

        for (ConfirmedDispute dispute : confirmed) {
            PaymentIntent intent = intents.require(merchant.merchantId(), dispute.intentId());
            String status = disputeStatusOf(dispute);
            if ("won".equals(status)) {
                assertEquals(PiState.SUCCEEDED, intent.state(), "a won dispute returns to the prior state");
            } else {
                assertEquals(PiState.DISPUTE_LOST, intent.state(), "a lost dispute is terminal");
            }
            assertEquals(1, count("select count(*) from disputes where payment_intent_id = ?",
                    dispute.intentId()), "one dispute row per intent");
        }
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());

        // replaying every dispute event again changes nothing
        List<ProcessorEvent> events = disputeEvents();
        Map<String, Integer> entriesBefore = entryCounts();
        Map<String, Integer> eventsBefore = eventCounts();
        for (ProcessorEvent event : events) {
            transactions.inTransaction(() -> disputes.apply(event));
        }
        assertEquals(entriesBefore, entryCounts(), "a replay posts no entries");
        assertEquals(eventsBefore, eventCounts(), "a replay publishes no events");
    }

    private record ConfirmedDispute(String intentId) {
    }

    private String confirmedIntent(String paymentMethod, long amountMinor) throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"CAD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String intentId = Json.id(created.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertNotNull(intentId);
        mockMvc.perform(post("/v1/payment_intents/" + intentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"" + paymentMethod + "\"}"))
                .andExpect(status().isOk());
        return intentId;
    }

    private ProcessorEvent opened(String intentId, String disputeRef, long amountMinor) {
        return new ProcessorEvent("evt_test_" + disputeRef, "dispute.opened", clock.instant(), Map.of(
                "object_id", intentId,
                "processor_ref", disputeRef,
                "charge_ref", "ch_test",
                "amount_minor", amountMinor,
                "currency", "CAD"));
    }

    private ProcessorEvent resolution(String type, String disputeRef) {
        return new ProcessorEvent("evt_test_" + disputeRef + "_r", type, clock.instant(), Map.of(
                "processor_ref", disputeRef,
                "amount_minor", 1L,
                "currency", "CAD"));
    }

    private void apply(ProcessorEvent event) {
        transactions.inTransaction(() -> disputes.apply(event));
    }

    private String disputeStatus(String disputeRef) {
        return jdbc.queryForObject("select status from disputes where processor_dispute_ref = ?",
                String.class, disputeRef);
    }

    private String disputeStatusOf(ConfirmedDispute dispute) {
        return jdbc.queryForObject("select status from disputes where payment_intent_id = ?",
                String.class, dispute.intentId());
    }

    private long resolvedDisputes() {
        Integer value = jdbc.queryForObject("select count(*) from disputes where merchant_id = ? "
                + "and status in ('won', 'lost')", Integer.class, merchant.merchantId().value());
        return value == null ? 0 : value;
    }

    private List<ProcessorEvent> disputeEvents() {
        List<ProcessorEvent> events = new ArrayList<>();
        String cursor = null;
        while (true) {
            ProcessorClient.EventPage page = processor.events(cursor, 100);
            for (ProcessorEvent event : page.events()) {
                if (event.type().startsWith("dispute.")) {
                    events.add(event);
                }
            }
            if (page.events().size() < 100) {
                return events;
            }
            cursor = page.events().getLast().id();
        }
    }

    private Map<String, Integer> entryCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String type : List.of("DISPUTE_DEBIT", "DISPUTE_REVERSAL")) {
            counts.put(type, count("select count(*) from journal_entries where merchant_id = ? and type = ?",
                    merchant.merchantId().value(), type));
        }
        return counts;
    }

    private Map<String, Integer> eventCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        String scope = "select id from payment_intents where merchant_id = ?";
        for (String type : List.of("dispute.opened", "dispute.won", "dispute.lost")) {
            counts.put(type, count("select count(*) from outbox_events where type = ? "
                    + "and aggregate_id in (" + scope + ")", type, merchant.merchantId().value()));
        }
        return counts;
    }

    private Map<String, Object> soleEntry(String type) {
        return jdbc.queryForMap("select id, forced from journal_entries where merchant_id = ? and type = ?",
                merchant.merchantId().value(), type);
    }

    private long postedTotal(String entryId) {
        Long total = jdbc.queryForObject("select coalesce(sum(amount_minor), 0) from postings where entry_id = ?",
                Long.class, entryId);
        return total == null ? 0 : total;
    }

    private long presentedBalance() {
        Account balance = accounts.findByCode(merchant.merchantId(), "merchant_balance", CurrencyCode.CAD)
                .orElseThrow();
        return ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).posted();
    }

    private long feeRevenue() {
        Account fee = accounts.findByCode(merchant.merchantId(), "fee_revenue", CurrencyCode.CAD).orElseThrow();
        return ledgers.forMerchant(merchant.merchantId()).balances(fee.id()).posted();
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
