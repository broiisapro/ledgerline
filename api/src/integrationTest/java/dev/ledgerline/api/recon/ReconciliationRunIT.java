package dev.ledgerline.api.recon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import dev.ledgerline.sim.FaultInjection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * FR-1.24's reconciliation core: the settlement file is fetched, stored and matched record by
 * record, and every record is classified exactly once — matched, {@code MISSING_IN_LEDGER},
 * {@code MISSING_IN_SETTLEMENT}, {@code DUPLICATE} or {@code AMOUNT_MISMATCH} — with both sides on
 * every break. The ledger side is built with fixtures (issue #95's acceptance note), so the suite
 * does not depend on the payments endpoints.
 */
@Import(ReconTestConfiguration.class)
class ReconciliationRunIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final LocalDate CLEAN_DATE = LocalDate.of(2026, 10, 10);
    private static final LocalDate CORRUPTED_DATE = LocalDate.of(2026, 10, 11);
    private static final LocalDate SCRIPTED_DATE = LocalDate.of(2026, 10, 12);
    private static final LocalDate SCRIPTED_DUPLICATE_DATE = LocalDate.of(2026, 10, 13);
    private static final LocalDate PAYOUT_DISPUTE_DATE = LocalDate.of(2026, 10, 14);

    @Autowired
    private ReconciliationService service;

    @Autowired
    private ReconTestProcessorClient processor;

    @Autowired
    private ReconTestClock clock;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    private ReconciliationFixtures fixtures;

    @BeforeEach
    void resetFixtures() {
        fixtures = ReconciliationFixtures.from(context);
        processor.clearScriptedSettlement();
        processor.faults(FaultInjection.clean(20261017));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
    }

    @Test
    void cleanFileMatchesTwoChargesAndARefundWithZeroBreaks() {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = instantAt(CLEAN_DATE, 10);
        clock.set(now);
        ReconciliationFixtures.Charge first = fixtures.charge(merchant, 10000, CAD, 320, now);
        ReconciliationFixtures.Charge second = fixtures.charge(merchant, 12000, CAD, 380, now.plusSeconds(3600));
        ReconciliationFixtures.Refund refund = fixtures.refund(first, 2500, now.plusSeconds(7200));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);

        ReconRun run = service.run(CLEAN_DATE);

        assertEquals("completed", run.status());
        assertEquals(3, run.matchedCount());
        assertEquals(0, run.breaksCount());
        assertEquals(Map.of(ReconBreakType.MISSING_IN_LEDGER, 0, ReconBreakType.MISSING_IN_SETTLEMENT, 0,
                ReconBreakType.DUPLICATE, 0, ReconBreakType.AMOUNT_MISMATCH, 0), run.breaksByType());
        assertNotNull(run.fileSha256());
        assertNotNull(run.completedAt());

        List<Record> records = dsl.fetch("SELECT processor_ref, record_type, matched_entry_id "
                + "FROM settlement_records WHERE run_id = ? ORDER BY record_no", run.id());
        assertEquals(3, records.size(), "every file record is stored exactly once");
        List<String> refs = records.stream().map(row -> row.get("processor_ref", String.class)).toList();
        assertTrue(refs.contains(first.processorRef()));
        assertTrue(refs.contains(second.processorRef()));
        assertTrue(refs.contains(refund.processorRef()));
        records.forEach(row -> assertNotNull(row.get("matched_entry_id", String.class),
                "a matched record links to its ledger entry"));

        service.run(CLEAN_DATE);
        assertEquals(2, dsl.fetch("SELECT 1 FROM payment_intent_events e JOIN payment_intents p ON p.id = e.intent_id "
                        + "WHERE e.type = 'settled' AND p.settlement_entry_id IS NOT NULL AND p.id IN (?, ?)",
                first.paymentIntentId(), second.paymentIntentId()).size(),
                "each settled charge has it in its history, once");

        Page<ReconBreak> breaks = service.breaks(run.id(), Optional.empty(), Cursor.NONE, 20);
        assertTrue(breaks.items().isEmpty(), "a clean run has no breaks");

        Page<ReconRun> runs = service.runs(Cursor.NONE, 20);
        assertTrue(runs.items().stream().anyMatch(stored -> stored.id().equals(run.id())));
        assertEquals(run.id(), service.findRun(run.id()).orElseThrow().id());
    }

    @Test
    void corruptedFileYieldsExactlyOneBreakOfEachKind() {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant start = instantAt(CORRUPTED_DATE, 10);
        clock.set(start);
        // the seed makes the simulator's deterministic corruption drop the second charge, duplicate
        // and skew the refund, and leave the first charge alone: one break of each produced kind
        processor.faults(new FaultInjection(0, 0, 0, 0, 0, 0.5, 0.5, 100, 0, 3));
        ReconciliationFixtures.Charge first = fixtures.charge(merchant, "pi_recon_corrupt_a", 10000, CAD, 320, start);
        ReconciliationFixtures.Charge second = fixtures.charge(merchant, "pi_recon_corrupt_b", 12000, CAD, 380,
                start.plusSeconds(60));
        ReconciliationFixtures.Refund refund = fixtures.refund(first, "re_recon_corrupt_c", 2500,
                start.plusSeconds(120));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);

        ReconRun run = service.run(CORRUPTED_DATE);

        assertEquals(1, run.matchedCount(), "only the untouched charge matches");
        assertEquals(Map.of(ReconBreakType.MISSING_IN_LEDGER, 0, ReconBreakType.MISSING_IN_SETTLEMENT, 1,
                ReconBreakType.DUPLICATE, 1, ReconBreakType.AMOUNT_MISMATCH, 1), run.breaksByType());

        List<ReconBreak> breaks = service.breaks(run.id(), Optional.empty(), Cursor.NONE, 20).items();
        assertEquals(3, breaks.size());
        assertEquals(3, breaks.stream().map(ReconBreak::id).distinct().count());
        assertEquals(2, breaks.stream().map(ReconBreak::processorRef).distinct().count(),
                "the refund's two breaks share its reference; the dropped charge is the second");
        Record classificationCounts = dsl.fetch("SELECT count(record_id) AS classified, "
                + "count(DISTINCT record_id) AS distinct_records FROM recon_breaks WHERE run_id = ?", run.id())
                .getFirst();
        assertEquals(classificationCounts.get("classified", Integer.class),
                classificationCounts.get("distinct_records", Integer.class),
                "each settlement record is classified exactly once");

        ReconBreak missing = breakOfType(breaks, ReconBreakType.MISSING_IN_SETTLEMENT);
        assertEquals("CHARGE", missing.recordType(), "the ledger side names the contract's record type");
        assertEquals(second.processorRef(), missing.processorRef());
        assertNull(missing.settlementGrossMinor(), "a missing-in-settlement break has no settlement side");
        assertEquals(12000L, missing.ledgerGrossMinor());
        assertEquals(second.captureEntryId(), missing.entryId());

        ReconBreak duplicate = breakOfType(breaks, ReconBreakType.DUPLICATE);
        assertEquals(refund.processorRef(), duplicate.processorRef());
        // the simulator duplicates the already-skewed row, so both copies carry the skewed gross
        assertEquals(-2400L, duplicate.settlementGrossMinor());
        assertEquals(2500L, duplicate.ledgerGrossMinor());
        assertTrue(duplicate.detail().contains("twice"), duplicate.detail());

        ReconBreak mismatch = breakOfType(breaks, ReconBreakType.AMOUNT_MISMATCH);
        assertEquals(refund.processorRef(), mismatch.processorRef());
        assertEquals(-2400L, mismatch.settlementGrossMinor());
        assertEquals(2500L, mismatch.ledgerGrossMinor());
    }

    @Test
    void aRecordWithNoLedgerSideIsMissingInLedger() {
        Instant now = instantAt(SCRIPTED_DATE, 10);
        processor.scriptSettlement(ReconciliationFixtures.file(SCRIPTED_DATE,
                ReconciliationFixtures.record("CHARGE", "ch_never_seen", "pi_never_seen:attempt_1",
                        "pi_never_seen", CAD, 4500, 30, now)));

        ReconRun run = service.run(SCRIPTED_DATE);

        assertEquals(0, run.matchedCount());
        assertEquals(Map.of(ReconBreakType.MISSING_IN_LEDGER, 1, ReconBreakType.MISSING_IN_SETTLEMENT, 0,
                ReconBreakType.DUPLICATE, 0, ReconBreakType.AMOUNT_MISMATCH, 0), run.breaksByType());
        ReconBreak break_ = service.breaks(run.id(), Optional.of(ReconBreakType.MISSING_IN_LEDGER),
                Cursor.NONE, 20).items().getFirst();
        assertEquals("ch_never_seen", break_.processorRef());
        assertEquals(4500L, break_.settlementGrossMinor());
        assertNull(break_.ledgerGrossMinor(), "a missing-in-ledger break has no ledger side");
        assertNull(break_.entryId());
    }

    @Test
    void theSameReferenceTwiceInTheFileIsADuplicate() {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = instantAt(SCRIPTED_DUPLICATE_DATE, 10);
        clock.set(now);
        ReconciliationFixtures.Charge charge = fixtures.charge(merchant, 10000, CAD, 320, now);
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        ProcessorClient.SettlementRecord record = ReconciliationFixtures.record("CHARGE",
                charge.processorRef(), charge.processorKey(), charge.paymentIntentId(), CAD, 10000, 30, now);
        processor.scriptSettlement(ReconciliationFixtures.file(SCRIPTED_DUPLICATE_DATE, record, record));

        ReconRun run = service.run(SCRIPTED_DUPLICATE_DATE);

        assertEquals(1, run.matchedCount());
        assertEquals(Map.of(ReconBreakType.MISSING_IN_LEDGER, 0, ReconBreakType.MISSING_IN_SETTLEMENT, 0,
                ReconBreakType.DUPLICATE, 1, ReconBreakType.AMOUNT_MISMATCH, 0), run.breaksByType());
        ReconBreak duplicate = service.breaks(run.id(), Optional.empty(), Cursor.NONE, 20).items().getFirst();
        assertEquals(ReconBreakType.DUPLICATE, duplicate.type());
        assertEquals(charge.processorRef(), duplicate.processorRef());
        assertEquals(10000L, duplicate.settlementGrossMinor(), "the file side is present");
    }

    @Test
    void payoutsAndDisputesMatchWithoutNewEntries() {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = instantAt(PAYOUT_DISPUTE_DATE, 10);
        clock.set(now);
        ReconciliationFixtures.Charge charge = fixtures.charge(merchant, 10000, CAD, 320, now);
        ReconciliationFixtures.Payout payout = fixtures.payout(merchant, 5000, CAD, now.plusSeconds(60));
        ReconciliationFixtures.Dispute dispute = fixtures.dispute(charge, 10000, 1500, true,
                now.plusSeconds(120), now.plusSeconds(180));
        assertEquals("won", dsl.fetch("SELECT status FROM disputes WHERE id = ?", dispute.disputeId())
                .getFirst().get("status", String.class));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        processor.scriptSettlement(ReconciliationFixtures.file(PAYOUT_DISPUTE_DATE,
                ReconciliationFixtures.record("CHARGE", charge.processorRef(), charge.processorKey(),
                        charge.paymentIntentId(), CAD, 10000, 30, now),
                ReconciliationFixtures.record("DISPUTE", dispute.processorRef(), charge.processorKey(),
                        charge.paymentIntentId(), CAD, -10000, 1500, now.plusSeconds(120)),
                ReconciliationFixtures.record("DISPUTE_REVERSAL", dispute.processorRef(), charge.processorKey(),
                        charge.paymentIntentId(), CAD, 10000, 0, now.plusSeconds(180)),
                ReconciliationFixtures.record("PAYOUT", payout.processorRef(), payout.processorKey(),
                        payout.payoutId(), CAD, -5000, 0, now.plusSeconds(60))));

        ReconRun run = service.run(PAYOUT_DISPUTE_DATE);

        assertEquals(4, run.matchedCount());
        assertEquals(0, run.breaksCount());
        assertEquals(dispute.openedEntryId(), matchedEntry(run.id(), dispute.processorRef(), "DISPUTE"));
        assertEquals(dispute.resolutionEntryId(),
                matchedEntry(run.id(), dispute.processorRef(), "DISPUTE_REVERSAL"));
        assertEquals(payout.entryId(), matchedEntry(run.id(), payout.processorRef(), "PAYOUT"));
        String chargeMatched = matchedEntry(run.id(), charge.processorRef(), "CHARGE");
        assertNotNull(chargeMatched, "the charge is settled by a new SETTLEMENT entry");
        assertNotEquals(charge.captureEntryId(), chargeMatched,
                "the matched entry of a settled charge is its settlement entry, not the capture");
    }

    private String matchedEntry(String runId, String processorRef, String recordType) {
        return dsl.fetch("SELECT matched_entry_id FROM settlement_records WHERE run_id = ? AND processor_ref = ? "
                + "AND record_type = ?", runId, processorRef, recordType)
                .getFirst().get("matched_entry_id", String.class);
    }

    private static ReconBreak breakOfType(List<ReconBreak> breaks, ReconBreakType type) {
        return breaks.stream().filter(item -> item.type() == type).findFirst()
                .orElseThrow(() -> new AssertionError("no break of type " + type + " in " + breaks));
    }

    private static Instant instantAt(LocalDate date, int hour) {
        return date.atTime(hour, 0).toInstant(java.time.ZoneOffset.UTC);
    }
}
