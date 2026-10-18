package dev.ledgerline.api.sim;

import java.time.LocalDate;

/**
 * The one operation {@code POST /sim-control/settlement/run} needs from reconciliation
 * (FR-1.24): run the settlement-date reconciliation and say how many settlement records it wrote.
 *
 * <p>Reconciliation is Epic 05 (agent-c's {@code ReconciliationService}); until that service is on
 * {@code main}, the demo bean answers {@code 501 not_implemented}, which is what the simulator
 * console shows for the button in the meantime. Wiring the real service is a one-bean change here,
 * with no controller or contract movement.
 */
public interface SettlementRun {

    Result run(LocalDate settlementDateUtc);

    /** What the console shows after a run: the date it covered and how many records it stored. */
    record Result(LocalDate settlementDate, int recordsWritten) {
    }
}
