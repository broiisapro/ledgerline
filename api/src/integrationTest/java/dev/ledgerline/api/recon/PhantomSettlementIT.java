package dev.ledgerline.api.recon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.sim.FaultInjection;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * Decision K39: the simulator's phantom settlement corruption adds a record whose processor
 * reference exists nowhere in the ledger, and the real reconciliation service classifies it
 * {@code MISSING_IN_LEDGER} with only the settlement side present. The charge that really exists
 * still matches, so the phantom is the only break.
 */
@Import(ReconTestConfiguration.class)
class PhantomSettlementIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 10, 15);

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

    @BeforeEach
    void resetFixtures() {
        processor.clearScriptedSettlement();
        processor.faults(FaultInjection.clean(20261017));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
    }

    @AfterEach
    void restoreCleanFaults() {
        // the processor client bean is shared by every reconciliation test context, so a phantom
        // left behind would corrupt the next class's file
        processor.faults(FaultInjection.clean(20261017));
    }

    @Test
    void aPhantomSettlementRecordIsMissingInLedger() {
        ReconciliationFixtures fixtures = ReconciliationFixtures.from(context);
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant occurredAt = BUSINESS_DATE.atTime(10, 0).toInstant(ZoneOffset.UTC);
        clock.set(occurredAt);
        ReconciliationFixtures.Charge charge = fixtures.charge(merchant, 10_000, CAD, 320, occurredAt);
        // exactly one phantom and no drop, duplicate or skew: the only break is the phantom
        processor.faults(new FaultInjection(0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 20261017));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);

        ReconRun run = service.run(BUSINESS_DATE);

        assertEquals("completed", run.status());
        assertEquals(1, run.matchedCount(), "the real charge still matches");
        assertEquals(Map.of(ReconBreakType.MISSING_IN_LEDGER, 1, ReconBreakType.MISSING_IN_SETTLEMENT, 0,
                ReconBreakType.DUPLICATE, 0, ReconBreakType.AMOUNT_MISMATCH, 0), run.breaksByType());
        assertEquals(1, run.breaksCount());

        List<ReconBreak> breaks = service.breaks(run.id(),
                Optional.of(ReconBreakType.MISSING_IN_LEDGER), Cursor.NONE, 20).items();
        assertEquals(1, breaks.size());
        ReconBreak phantom = breaks.getFirst();
        assertNotNull(phantom.processorRef(), "the file side names the phantom reference");
        assertTrue(phantom.processorRef().startsWith("ch_"), phantom.processorRef());
        assertEquals("CHARGE", phantom.recordType());
        assertNotNull(phantom.settlementGrossMinor());
        assertNull(phantom.ledgerGrossMinor(), "a missing-in-ledger break has no ledger side");
        assertNull(phantom.entryId());
        assertTrue(processor.engine().chargeByRef(phantom.processorRef()).isEmpty(),
                "the phantom reference exists nowhere in the simulator's ledger-facing state");

        List<Record> records = dsl.fetch("SELECT processor_ref, matched_entry_id FROM settlement_records "
                + "WHERE run_id = ? ORDER BY record_no", run.id());
        assertEquals(2, records.size(), "one real record and one phantom are imported");
        Record matched = records.stream()
                .filter(row -> charge.processorRef().equals(row.get("processor_ref", String.class)))
                .findFirst().orElseThrow();
        assertNotNull(matched.get("matched_entry_id", String.class));
        Record phantomRecord = records.stream()
                .filter(row -> phantom.processorRef().equals(row.get("processor_ref", String.class)))
                .findFirst().orElseThrow();
        assertNull(phantomRecord.get("matched_entry_id", String.class));
    }
}
