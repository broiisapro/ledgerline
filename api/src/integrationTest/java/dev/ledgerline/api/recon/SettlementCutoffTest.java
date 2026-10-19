package dev.ledgerline.api.recon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * FR-1.24's UTC business day: a charge at 23:30 America/Toronto is 04:30 UTC the next day, and it
 * belongs to the next day's settlement run. The classic timezone-cutoff bug is bucketing ledger
 * items by a local date; with {@code America/Toronto} the run before the local midnight would claim
 * the charge and report it as missing from a file that (correctly) does not contain it.
 */
@Import(ReconTestConfiguration.class)
class SettlementCutoffTest extends PostgresIT {

    private static final ZoneId TORONTO = ZoneId.of("America/Toronto");
    private static final LocalDate LOCAL_BUSINESS_DATE = LocalDate.of(2027, 2, 10);
    private static final LocalDate UTC_BUSINESS_DATE = LocalDate.of(2027, 2, 11);
    private static final Instant AFTER_THE_RUNS = Instant.parse("2027-02-12T12:00:00Z");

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
        processor.faults(dev.ledgerline.sim.FaultInjection.clean(20261017));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
    }

    @Test
    void utcBusinessDayNotLocalDay() {
        // 23:30 on a Toronto winter evening is 04:30 UTC the next day (Toronto is UTC-5 in
        // February), so the charge belongs to the next UTC business date, not the local one
        Instant chargedAt = LocalDateTime.of(2027, 2, 10, 23, 30).atZone(TORONTO).toInstant();
        assertEquals("2027-02-11T04:30:00Z", chargedAt.toString());
        assertEquals(LOCAL_BUSINESS_DATE, chargedAt.atZone(TORONTO).toLocalDate());
        assertEquals(UTC_BUSINESS_DATE, chargedAt.atZone(ZoneOffset.UTC).toLocalDate());

        AuthTestSupport.NewMerchant merchant = fixtures.merchant(CurrencyCode.CAD);
        clock.set(chargedAt);
        ReconciliationFixtures.Charge charge = fixtures.charge(merchant, 10000, CurrencyCode.CAD, 320, chargedAt);
        clock.set(AFTER_THE_RUNS);

        ReconRun localDateRun = service.run(LOCAL_BUSINESS_DATE);
        assertEquals(0, localDateRun.matchedCount());
        assertEquals(0, localDateRun.breaksCount(),
                "the charge belongs to the next UTC business date, so the local date's run has nothing "
                        + "to report (a local-zone implementation reports it MISSING_IN_SETTLEMENT)");

        ReconRun utcDateRun = service.run(UTC_BUSINESS_DATE);
        assertEquals(1, utcDateRun.matchedCount(), "the charge lands in the next UTC business date's run");
        assertEquals(0, utcDateRun.breaksCount());
        String settlementEntry = dsl.fetch("SELECT settlement_entry_id FROM payment_intents WHERE id = ?",
                charge.paymentIntentId()).getFirst().get("settlement_entry_id", String.class);
        assertNotNull(settlementEntry, "the charge settles in the UTC business date's run");
    }
}
