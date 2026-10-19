package dev.ledgerline.api.sim;

import java.time.LocalDate;

/**
 * The one operation {@code POST /sim-control/settlement/run} needs from reconciliation
 * (FR-1.24): run the settlement-date reconciliation and say how many settlement records it
 * imported.
 *
 * <p>Reconciliation is Epic 05's {@code ReconciliationService}; the demo bean adapts it, so the
 * controller, the contract and the tests did not move when that service landed.
 */
public interface SettlementRun {

    Result run(LocalDate settlementDateUtc);

    /** What the console shows after a run: the date it covered and how many records it stored. */
    record Result(LocalDate settlementDate, int recordsWritten) {
    }
}
