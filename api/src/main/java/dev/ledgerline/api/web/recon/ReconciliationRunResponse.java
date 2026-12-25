package dev.ledgerline.api.web.recon;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.recon.ReconBreakType;
import dev.ledgerline.api.recon.ReconRun;
import dev.ledgerline.api.recon.ReconRunType;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * The contract's {@code ReconciliationRun}: the stored report of one run, with the breaks by type.
 * The record is rendered with the application's snake_case strategy, so the fields travel exactly
 * as the specification documents them.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReconciliationRunResponse(String id, LocalDate settlementDate, String runType, String status, String startedAt,
                                        String completedAt, int matchedCount, int breaksCount,
                                        BreaksByType breaksByType) {

    /** The contract's {@code ReconciliationBreakCounts}. */
    public record BreaksByType(int missingInLedger, int missingInSettlement, int duplicate, int amountMismatch,
                               int total) {
    }

    public static ReconciliationRunResponse from(ReconRun run) {
        return new ReconciliationRunResponse(run.id(), run.settlementDate(),
                // the contract: absent means card
                run.type() == ReconRunType.CARD ? null : run.type().wireName(), run.status(),
                format(run.startedAt()), run.completedAt() == null ? null : format(run.completedAt()),
                run.matchedCount(), run.breaksCount(), new BreaksByType(
                        count(run, ReconBreakType.MISSING_IN_LEDGER),
                        count(run, ReconBreakType.MISSING_IN_SETTLEMENT),
                        count(run, ReconBreakType.DUPLICATE),
                        count(run, ReconBreakType.AMOUNT_MISMATCH),
                        run.breaksCount()));
    }

    private static int count(ReconRun run, ReconBreakType type) {
        return run.breaksByType().getOrDefault(type, 0);
    }

    static String format(java.time.Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }
}
