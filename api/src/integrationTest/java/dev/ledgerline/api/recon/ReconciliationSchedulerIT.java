package dev.ledgerline.api.recon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.ledgerline.api.PostgresIT;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * FR-1.24's daily run: once the injected clock passes 06:00 UTC, the scheduler reconciles the
 * previous UTC business date, once per simulated day. The worker is off in the integration-test
 * base class, so the test constructs it with a movable clock and calls {@link
 * ReconciliationScheduler#runDue()} directly.
 */
@Import(ReconTestConfiguration.class)
class ReconciliationSchedulerIT extends PostgresIT {

    private static final LocalDate SCHEDULED_DATE = LocalDate.of(2025, 12, 31);

    @Autowired
    private ReconciliationService service;

    @Autowired
    private ReconTestClock clock;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    private ReconciliationScheduler scheduler;

    @BeforeEach
    void setUp() {
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        scheduler = new ReconciliationScheduler(service, clock);
    }

    @Test
    void reconcilesThePreviousUtcBusinessDateOncePerSimulatedDay() {
        // before 06:00 UTC nothing is due
        clock.set(Instant.parse("2026-01-01T05:59:00Z"));
        scheduler.runDue();
        assertNull(runOf(SCHEDULED_DATE), "no run before the 06:00 UTC boundary");

        // 06:00 UTC triggers the previous UTC business date
        clock.set(Instant.parse("2026-01-01T06:00:00Z"));
        scheduler.runDue();
        assertEquals("completed", dsl.fetch("SELECT status FROM recon_runs WHERE settlement_date = ?",
                SCHEDULED_DATE).getFirst().get("status", String.class));

        // the card processor's file and the bank rail's
        assertEquals(List.of("card", "rail"), dsl.fetch("SELECT run_type FROM recon_runs WHERE settlement_date = ? "
                + "ORDER BY run_type", SCHEDULED_DATE).getValues("run_type", String.class));

        // the same simulated day does not run again
        int runsAfterFirst = runCount();
        scheduler.runDue();
        clock.set(Instant.parse("2026-01-01T23:59:00Z"));
        scheduler.runDue();
        assertEquals(runsAfterFirst, runCount(), "one run per simulated business day");

        // the next day's 06:00 makes the next business date due
        clock.set(Instant.parse("2026-01-02T06:00:00Z"));
        scheduler.runDue();
        assertEquals("completed", dsl.fetch("SELECT status FROM recon_runs WHERE settlement_date = ?",
                SCHEDULED_DATE.plusDays(1)).getFirst().get("status", String.class));
    }

    private String runOf(LocalDate date) {
        return dsl.fetch("SELECT id FROM recon_runs WHERE settlement_date = ?", date)
                .stream().findFirst().map(row -> row.get("id", String.class)).orElse(null);
    }

    private int runCount() {
        return dsl.fetch("SELECT count(*) FROM recon_runs").getFirst().get(0, Integer.class);
    }
}
