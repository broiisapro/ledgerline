package dev.ledgerline.api.recon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.sim.FaultInjection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * Decision K47: a paid payout belongs to the UTC business date of the rail's resolution, which the
 * {@code payout.paid} event carried into {@code payouts.paid_at}, not to the moment the event
 * consumer applied it. A payout the rail resolved at 23:59:58 and the consumer applied at 00:00:03
 * the next day therefore matches on the resolution date and produces no break on either date. The
 * classic bug is bucketing by {@code updated_at}: the next day's run then sees a ledger item that
 * its own file does not contain and reports {@code MISSING_IN_SETTLEMENT}.
 */
@Import(ReconTestConfiguration.class)
class PayoutSettlementDateIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final LocalDate RESOLUTION_DATE = LocalDate.of(2026, 10, 8);
    private static final LocalDate NEXT_DATE = RESOLUTION_DATE.plusDays(1);
    private static final Instant RESOLVED_AT = Instant.parse("2026-10-08T23:59:58Z");
    private static final Instant APPLIED_AT = Instant.parse("2026-10-09T00:00:03Z");
    // Settlement dates are unique across the integration suite: every class shares the one
    // Testcontainers database and recon_runs.settlement_date is unique, so a date another class
    // already completed would be replayed here instead of reconciled.
    private static final LocalDate FALLBACK_DATE = LocalDate.of(2027, 3, 1);
    private static final LocalDate FALLBACK_NEXT_DATE = FALLBACK_DATE.plusDays(1);
    private static final Instant FALLBACK_LAST_UPDATE = Instant.parse("2027-03-01T23:59:58Z");
    private static final long AMOUNT_MINOR = 5_000;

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
    void aPayoutResolvedBeforeMidnightAndAppliedAfterItSettlesOnTheResolutionDate() {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant(CAD);
        clock.set(RESOLVED_AT.minusSeconds(60));
        ReconciliationFixtures.Payout payout = fixtures.payout(merchant, AMOUNT_MINOR, CAD,
                RESOLVED_AT, APPLIED_AT);
        // the rail's file carries the payout on its resolution date only, exactly as the simulator
        // buckets by resolvesAt
        processor.scriptSettlement(RESOLUTION_DATE, ReconciliationFixtures.file(RESOLUTION_DATE,
                ReconciliationFixtures.record("PAYOUT", payout.processorRef(), payout.processorKey(),
                        payout.payoutId(), CAD, -AMOUNT_MINOR, 0, RESOLVED_AT)));
        processor.scriptSettlement(NEXT_DATE, ReconciliationFixtures.file(NEXT_DATE));
        clock.set(APPLIED_AT);

        ReconRun resolutionDateRun = service.run(RESOLUTION_DATE);

        assertEquals(0, resolutionDateRun.breaksCount(),
                "the resolution date's file and the ledger agree: no break on the right date");
        assertEquals(1, resolutionDateRun.matchedCount());
        assertEquals(payout.entryId(), matchedEntry(resolutionDateRun.id(), payout.processorRef()),
                "the payout matches without a new entry (K31)");

        ReconRun nextDayRun = service.run(NEXT_DATE);

        assertEquals(0, nextDayRun.matchedCount());
        assertEquals(0, nextDayRun.breaksCount(),
                "the payout is not a ledger item of the day the event was applied, so the next day's "
                        + "file has nothing missing (bucketing by updated_at reports it MISSING_IN_SETTLEMENT)");
    }

    @Test
    void aPayoutWithoutResolutionInstantFallsBackToItsLastUpdate() {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant(CAD);
        clock.set(FALLBACK_LAST_UPDATE.minusSeconds(60));
        ReconciliationFixtures.Payout payout = fixtures.payout(merchant, AMOUNT_MINOR, CAD,
                null, FALLBACK_LAST_UPDATE);
        processor.scriptSettlement(FALLBACK_DATE, ReconciliationFixtures.file(FALLBACK_DATE));
        processor.scriptSettlement(FALLBACK_NEXT_DATE, ReconciliationFixtures.file(FALLBACK_NEXT_DATE));
        clock.set(FALLBACK_LAST_UPDATE.plusSeconds(5));

        ReconRun resolutionDateRun = service.run(FALLBACK_DATE);

        assertEquals(1, resolutionDateRun.breaksByType().get(ReconBreakType.MISSING_IN_SETTLEMENT),
                "a row without paid_at falls back to updated_at, so its date still scans it");
        ReconBreak break_ = service.breaks(resolutionDateRun.id(),
                Optional.of(ReconBreakType.MISSING_IN_SETTLEMENT), Cursor.NONE, 20)
                .items().getFirst();
        assertEquals(payout.processorRef(), break_.processorRef());
        assertEquals(payout.payoutId(), break_.ledgerlineObjectId());

        ReconRun nextDayRun = service.run(FALLBACK_NEXT_DATE);

        assertEquals(0, nextDayRun.breaksByType().get(ReconBreakType.MISSING_IN_SETTLEMENT),
                "the fallback date is the row's updated_at, not the next day");
    }

    private String matchedEntry(String runId, String processorRef) {
        String entryId = dsl.fetch("SELECT matched_entry_id FROM settlement_records "
                        + "WHERE run_id = ? AND processor_ref = ? AND record_type = 'PAYOUT'",
                runId, processorRef).getFirst().get("matched_entry_id", String.class);
        assertNotNull(entryId, "the matched settlement record links to the payout's entry");
        return entryId;
    }
}
