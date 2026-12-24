package dev.ledgerline.api.recon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.TrialBalance;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * FR-1.24's re-run claim: the first run of a date posts the settlement entries of FR-1.12 (PENDING to
 * POSTED plus the processor's own fee), funds become available only then, and re-running the same
 * date posts nothing new and answers with the stored report. The guards behind the claim are the
 * settled-entry columns and their conditional updates, so two concurrent runs of dates whose files
 * share a reference still settle it exactly once.
 */
@Import(ReconTestConfiguration.class)
class ReconciliationRerunIdempotentIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final LocalDate RERUN_DATE = LocalDate.of(2026, 10, 5);
    private static final LocalDate RACE_DATE_A = LocalDate.of(2026, 10, 6);
    private static final LocalDate RACE_DATE_B = LocalDate.of(2026, 10, 7);
    // the test classes share a database and a date has one run, so no other class may use this date
    private static final LocalDate SAME_DATE = LocalDate.of(2026, 9, 25);
    private static final LocalDate CARD_AND_RAIL_DATE = LocalDate.of(2026, 9, 24);

    @Autowired
    private ReconciliationService service;

    @Autowired
    private ReconTestProcessorClient processor;

    @Autowired
    private ReconTestClock clock;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    private ReconciliationFixtures fixtures;

    @BeforeEach
    void resetFixtures() {
        fixtures = ReconciliationFixtures.from(context);
        processor.clearScriptedSettlement();
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
    }

    @Test
    void settlementMovesFundsFromPendingToPostedAndARerunChangesNothing() {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = RERUN_DATE.atTime(10, 0).toInstant(java.time.ZoneOffset.UTC);
        clock.set(now);
        ReconciliationFixtures.Charge charge = fixtures.charge(merchant, 10000, CAD, 320, now);
        ReconciliationFixtures.Refund refund = fixtures.refund(charge, 2500, now.plusSeconds(60));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);

        String merchantBalance = fixtures.accountId(merchant.merchantId(), "merchant_balance", CAD);
        MerchantId merchantId = merchant.merchantId();
        Balances before = ledgers.forMerchant(merchantId).balances(new AccountId(merchantBalance));
        assertEquals(0, before.available(), "nothing is available while the capture is PENDING");
        assertEquals(7180, before.pending(), "net capture minus the pending refund, before settlement");
        assertEquals(0, before.posted());

        ReconRun first = service.run(RERUN_DATE);

        assertEquals(2, first.matchedCount());
        assertEquals(0, first.breaksCount());
        Balances after = ledgers.forMerchant(merchantId).balances(new AccountId(merchantBalance));
        assertEquals(7180, after.available(), "available only after settlement, minus the refund");
        assertEquals(7180, after.posted());
        assertEquals(after.posted(), after.pending(), "the PENDING layer is empty after settlement");
        TrialBalance trial = ledgers.forMerchant(merchantId).trialBalance(Optional.empty());
        for (Layer layer : Layer.values()) {
            assertEquals(0, trial.totals(CAD, layer).net(), "trial balance zero in " + layer);
        }

        String chargeEntry = settlementEntryOfIntent(charge.paymentIntentId());
        String refundEntry = settlementEntryOfRefund(refund.refundId());
        assertNotNull(chargeEntry, "the charge records its settlement entry");
        assertNotNull(refundEntry, "the refund records its settlement entry");
        assertNotEquals(charge.captureEntryId(), chargeEntry, "the settlement entry is a new entry");
        assertEquals(2, settlementEntryCount(merchantId), "one settlement entry per matched record");

        ReconRun replay = service.run(RERUN_DATE);

        assertEquals(first.id(), replay.id(), "the re-run reuses the date's run row");
        assertEquals(first.matchedCount(), replay.matchedCount());
        assertEquals(first.breaksByType(), replay.breaksByType());
        assertEquals(first.completedAt(), replay.completedAt());
        assertEquals(2, settlementEntryCount(merchantId), "a re-run posts nothing new");
        assertEquals(chargeEntry, settlementEntryOfIntent(charge.paymentIntentId()),
                "the settled-entry column is never rewritten");
        assertEquals(refundEntry, settlementEntryOfRefund(refund.refundId()));

        Balances replayed = ledgers.forMerchant(merchantId).balances(new AccountId(merchantBalance));
        assertEquals(after.available(), replayed.available());
        assertEquals(after.pending(), replayed.pending());
    }

    @Test
    void concurrentRunsOfDatesSharingAReferenceSettleItExactlyOnce() throws Exception {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = RACE_DATE_A.atTime(10, 0).toInstant(java.time.ZoneOffset.UTC);
        clock.set(now);
        ReconciliationFixtures.Charge charge = fixtures.charge(merchant, 10000, CAD, 320, now);
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        var record = ReconciliationFixtures.record("CHARGE", charge.processorRef(), charge.processorKey(),
                charge.paymentIntentId(), CAD, 10000, 30, now);
        processor.scriptSettlement(RACE_DATE_A, ReconciliationFixtures.file(RACE_DATE_A, record));
        processor.scriptSettlement(RACE_DATE_B, ReconciliationFixtures.file(RACE_DATE_B, record));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<ReconRun> runA = () -> service.run(RACE_DATE_A);
            Callable<ReconRun> runB = () -> service.run(RACE_DATE_B);
            List<Future<ReconRun>> results = pool.invokeAll(List.of(runA, runB));
            ReconRun first = results.get(0).get();
            ReconRun second = results.get(1).get();
            assertEquals("completed", first.status());
            assertEquals("completed", second.status());
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, settlementEntryCount(merchant.merchantId()),
                "the conditional settled-entry update lets exactly one run settle the charge");
        assertNotNull(settlementEntryOfIntent(charge.paymentIntentId()));
        List<Integer> matched = dsl.fetch("SELECT matched_count FROM recon_runs WHERE settlement_date IN (?, ?) "
                + "ORDER BY settlement_date", RACE_DATE_A, RACE_DATE_B)
                .map(row -> row.get(0, Integer.class));
        assertEquals(1, matched.stream().mapToInt(Integer::intValue).sum(),
                "one run matches the charge; the other reports it as a duplicate");
    }

    /**
     * Several runs of one date at once: one imports and settles the file, the others wait for it and
     * report the same run.
     */
    @Test
    void concurrentRunsOfOneDateShareOneRunAndSettleOnce() throws Exception {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = SAME_DATE.atTime(10, 0).toInstant(java.time.ZoneOffset.UTC);
        clock.set(now);
        fixtures.charge(merchant, 10000, CAD, 320, now);
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        int runs = 6;
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(runs);
        Set<ReconRun> reports = new HashSet<>();
        try {
            List<Future<ReconRun>> results = new ArrayList<>();
            for (int index = 0; index < runs; index++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return service.run(SAME_DATE);
                }));
            }
            start.countDown();
            for (Future<ReconRun> result : results) {
                reports.add(result.get());
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, reports.size(), "every caller gets the same stored report");
        assertEquals(1, reports.iterator().next().matchedCount());
        assertEquals(1, settlementEntryCount(merchant.merchantId()));
    }

    /**
     * The database still allows one run per date, whatever its type; this test runs once that older
     * rule is gone.
     */
    @Test
    void aRailRunOfTheSameDateIsNotTakenForTheCardRun() {
        assumeFalse(dsl.fetchExists(DSL.selectOne().from("pg_constraint")
                .where("conname = 'recon_runs_settlement_date_key'")), "a date can only have one run yet");
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = CARD_AND_RAIL_DATE.atTime(10, 0).toInstant(java.time.ZoneOffset.UTC);
        clock.set(now);
        fixtures.charge(merchant, 10000, CAD, 320, now);
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        dsl.execute("INSERT INTO recon_runs (id, settlement_date, run_type, status, file_sha256, started_at) "
                + "VALUES ('rr_rail_same_date', ?, 'rail', 'running', repeat('0', 64), now())", CARD_AND_RAIL_DATE);

        ReconRun card = service.run(CARD_AND_RAIL_DATE);

        assertNotEquals("rr_rail_same_date", card.id());
        assertEquals(1, card.matchedCount());
        assertEquals(1, settlementEntryCount(merchant.merchantId()));
        assertEquals("running", dsl.fetch("SELECT status FROM recon_runs WHERE id = 'rr_rail_same_date'")
                .getFirst().get("status", String.class), "the rail run is left alone");
    }

    private String settlementEntryOfIntent(String paymentIntentId) {
        return dsl.fetch("SELECT settlement_entry_id FROM payment_intents WHERE id = ?", paymentIntentId)
                .getFirst().get("settlement_entry_id", String.class);
    }

    private String settlementEntryOfRefund(String refundId) {
        return dsl.fetch("SELECT settlement_entry_id FROM refunds WHERE id = ?", refundId)
                .getFirst().get("settlement_entry_id", String.class);
    }

    private int settlementEntryCount(MerchantId merchantId) {
        return dsl.fetch("SELECT count(*) FROM journal_entries WHERE type = 'SETTLEMENT' AND merchant_id = ?",
                merchantId.value()).getFirst().get(0, Integer.class);
    }
}
