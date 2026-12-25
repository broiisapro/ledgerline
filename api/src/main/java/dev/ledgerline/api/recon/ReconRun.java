package dev.ledgerline.api.recon;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;

/**
 * One reconciliation run's report (FR-1.24): the UTC business date the settlement file covers, the
 * file's SHA-256, how many records matched, and the breaks by type. The stored form of this report
 * is what makes re-running the same date answer with the same report.
 */
public record ReconRun(String id, ReconRunType type, LocalDate settlementDate, String status, String fileSha256,
                       int matchedCount, Map<ReconBreakType, Integer> breaksByType,
                       Instant startedAt, Instant completedAt) {

    public ReconRun {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(settlementDate, "settlementDate");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(breaksByType, "breaksByType");
        breaksByType = Map.copyOf(breaksByType);
    }

    /** The number of breaks across all types. */
    public int breaksCount() {
        return breaksByType.values().stream().mapToInt(Integer::intValue).sum();
    }
}
