package dev.ledgerline.api.recon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.sim.FaultInjection;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Epic 05's end-to-end flow (issue #98): payments are confirmed and refunded through the real
 * endpoints, and the settlement file the simulated processor produces is reconciled through
 * {@code POST /v1/reconciliation/runs}.
 *
 * <p>The clean run matches two charges and one partial refund, posts their settlement entries
 * (PENDING to POSTED plus the processor's own fee), leaves the trial balance zero per currency and
 * layer, and moves the captures and the refund out of the pending layer. The corrupted run uses the
 * simulator's real drop/duplicate/skew corruption and asserts one break of each produced kind, with
 * both sides.
 *
 * <p>The merchant is funded with an OPENING entry first because a refund must be covered by
 * available funds and, before reconciliation, the captures are still PENDING; the funding entry has
 * no processor reference and is invisible to reconciliation.
 */
@AutoConfigureMockMvc
@Import(ReconTestConfiguration.class)
class EpicFiveFlowIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final LocalDate CLEAN_DATE = LocalDate.of(2026, 9, 20);
    private static final LocalDate CORRUPTED_DATE = LocalDate.of(2026, 9, 21);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private ReconTestProcessorClient processor;

    @Autowired
    private ReconTestClock clock;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void setUp() {
        processor.clearScriptedSettlement();
        processor.faults(FaultInjection.clean(20261017));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        merchant = AuthTestSupport.from(context).newMerchant(CAD);
        seedAvailableFunds(100_000);
    }

    @Test
    void twoChargesAndAPartialRefundReconcileCleanlyAndMoveToPosted() throws Exception {
        clock.set(CLEAN_DATE.atTime(10, 0).toInstant(ZoneOffset.UTC));
        String first = confirmedIntent(10_000);
        String second = confirmedIntent(12_000);
        MvcResult refund = mockMvc.perform(post("/v1/refunds")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_intent\":\"" + first + "\",\"amount_minor\":2500,"
                                + "\"reason\":\"requested_by_customer\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String refundId = com.jayway.jsonpath.JsonPath.read(
                refund.getResponse().getContentAsString(), "$.id");
        clock.set(Instant.parse("2026-09-22T12:00:00Z"));

        int settlementEntriesBefore = settlementEntryCount();
        assertEquals(0, settlementEntriesBefore, "no settlement entries before reconciliation");
        assertEquals(3, pendingDeltaAccounts(), "the captures and the refund are still PENDING");

        MvcResult run = mockMvc.perform(post("/v1/reconciliation/runs")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlement_date\":\"" + CLEAN_DATE + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                        "$.matched_count").value(3))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                        "$.breaks_count").value(0))
                .andReturn();
        String runId = com.jayway.jsonpath.JsonPath.read(run.getResponse().getContentAsString(), "$.id");

        String firstEntry = settlementEntryOfIntent(first);
        String secondEntry = settlementEntryOfIntent(second);
        String refundEntry = settlementEntryOfRefund(refundId);
        assertNotNull(firstEntry, "the first capture is settled");
        assertNotNull(secondEntry, "the second capture is settled");
        assertNotNull(refundEntry, "the refund is settled");
        assertEquals(3, settlementEntryCount(), "one settlement entry per matched record");

        assertEquals(0, pendingDeltaAccounts(), "captures and refund moved out of the PENDING layer");
        assertTrialZeroPerCurrencyAndLayer("after the clean run");
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());

        // merchant_balance: 100000 opening + 9680 + 11622 - 2500 refund = 118802 available
        var balance = ledgers.forMerchant(merchant.merchantId())
                .balances(new AccountId(accountId("merchant_balance")));
        assertEquals(118_802, balance.available(), "the settled net capture is available");
        assertEquals(balance.posted(), balance.pending(), "nothing is left in the pending presentation");

        List<Record> records = dsl.fetch("SELECT record_type, matched_entry_id FROM settlement_records "
                + "WHERE run_id = ? ORDER BY record_no", runId);
        assertEquals(3, records.size(), "the three file records were imported once each");
        records.forEach(row -> assertNotNull(row.get("matched_entry_id", String.class)));
    }

    @Test
    void corruptedSettlementYieldsExactlyOneBreakOfEachKind() throws Exception {
        clock.set(CORRUPTED_DATE.atTime(10, 0).toInstant(ZoneOffset.UTC));
        String first = confirmedIntent(10_000);
        confirmedIntent(12_000);
        mockMvc.perform(post("/v1/refunds")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_intent\":\"" + first + "\",\"amount_minor\":2500}"))
                .andExpect(status().isCreated());
        clock.set(Instant.parse("2026-09-22T12:00:00Z"));

        // The simulator's corruption draws per record from the seed, and the processor references
        // are fixed once the calls were made, so the test searches the seed space for one that
        // drops one record, duplicates one and skews a record that survives.
        long seed = seedThatCorruptsOneOfEachKind();
        processor.faults(new FaultInjection(0, 0, 0, 0, 0, 0.5, 0.5, 100, 0, seed));

        mockMvc.perform(post("/v1/reconciliation/runs")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlement_date\":\"" + CORRUPTED_DATE + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                        "$.matched_count").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                        "$.breaks_count").value(3))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                        "$.breaks_by_type.missing_in_settlement").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                        "$.breaks_by_type.duplicate").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                        "$.breaks_by_type.amount_mismatch").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                        "$.breaks_by_type.missing_in_ledger").value(0));

        assertEquals(1, settlementEntryCount(), "only the untouched charge settles");
        assertTrialZeroPerCurrencyAndLayer("after the corrupted run");
    }

    /**
     * The first seed in a bounded search whose corrupted file drops exactly one of the three
     * records, duplicates exactly one, and leaves the skewed record in place — the shape the
     * simulator's corruption knobs are documented to produce.
     */
    private long seedThatCorruptsOneOfEachKind() {
        for (long seed = 1; seed <= 2_000; seed++) {
            processor.faults(new FaultInjection(0, 0, 0, 0, 0, 0.5, 0.5, 100, 0, seed));
            var file = processor.settlement(CORRUPTED_DATE);
            Map<String, Integer> counts = new TreeMap<>();
            boolean skewed = false;
            for (var record : file.records()) {
                counts.merge(record.recordType() + "#" + record.processorRef(), 1, Integer::sum);
                long ledgerAmount = switch (record.recordType()) {
                    case "REFUND", "DISPUTE", "PAYOUT" -> -record.grossMinor();
                    default -> record.grossMinor();
                };
                boolean knownBaseAmount = "REFUND".equals(record.recordType())
                        ? ledgerAmount == 2_500
                        : ledgerAmount == 10_000 || ledgerAmount == 12_000;
                if (!knownBaseAmount) {
                    skewed = true;
                }
            }
            long dropped = 3 - counts.size();
            long duplicated = counts.values().stream().filter(count -> count > 1).count();
            if (dropped == 1 && duplicated == 1 && skewed) {
                return seed;
            }
        }
        throw new AssertionError("the simulator never produced the documented corruption shape");
    }

    private void seedAvailableFunds(long amountMinor) {
        Account balance = account("merchant_balance");
        Account equity = account("platform_equity");
        var result = ledgers.engineForMerchant(merchant.merchantId()).postWithoutFundsGuard(new EntryRequest(
                EntryType.OPENING, "test funding for refund availability", List.of(
                        new PostingRequest(equity.id(), amountMinor, CAD, Layer.POSTED),
                        new PostingRequest(balance.id(), -amountMinor, CAD, Layer.POSTED))));
        assertTrue(result instanceof dev.ledgerline.core.PostResult.Posted, "the funding entry must post");
    }

    private String confirmedIntent(long amountMinor) throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"CAD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String intentId = com.jayway.jsonpath.JsonPath.read(
                created.getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/v1/payment_intents/" + intentId + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"pm_test_visa\"}"))
                .andExpect(status().isOk());
        return intentId;
    }

    private void assertTrialZeroPerCurrencyAndLayer(String step) {
        var trial = ledgers.forMerchant(merchant.merchantId()).trialBalance(Optional.empty());
        assertTrue(trial.balanced(), "every currency and layer nets to zero " + step);
        for (CurrencyCode currency : trial.byCurrency().keySet()) {
            for (Layer layer : Layer.values()) {
                assertEquals(0, trial.totals(currency, layer).net(), "trial balance zero in "
                        + currency + "/" + layer + " " + step);
            }
        }
    }

    private int pendingDeltaAccounts() {
        return dsl.fetch("SELECT count(*) FROM account_balances ab JOIN accounts a ON a.id = ab.account_id "
                + "WHERE a.merchant_id = ? AND ab.pending_delta <> 0", merchant.merchantId().value())
                .getFirst().get(0, Integer.class);
    }

    private String settlementEntryOfIntent(String paymentIntentId) {
        return dsl.fetch("SELECT settlement_entry_id FROM payment_intents WHERE id = ?", paymentIntentId)
                .getFirst().get("settlement_entry_id", String.class);
    }

    private String settlementEntryOfRefund(String refundId) {
        return dsl.fetch("SELECT settlement_entry_id FROM refunds WHERE id = ?", refundId)
                .getFirst().get("settlement_entry_id", String.class);
    }

    private int settlementEntryCount() {
        return dsl.fetch("SELECT count(*) FROM journal_entries WHERE type = 'SETTLEMENT' AND merchant_id = ?",
                merchant.merchantId().value()).getFirst().get(0, Integer.class);
    }

    private String accountId(String code) {
        return account(code).id().value();
    }

    private Account account(String code) {
        return accounts.findByCode(merchant.merchantId(), code, CAD)
                .orElseThrow(() -> new IllegalStateException("no " + code + " account"));
    }

    private static String key() {
        return "ik-" + UUID.randomUUID();
    }
}
