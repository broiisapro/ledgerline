package dev.ledgerline.core;

import java.util.List;
import java.util.Objects;

/**
 * Result of {@link LedgerService#verifyIntegrity()}: whether the balance projection still equals a
 * recomputation from the raw postings, and whether every entry balances.
 */
public record IntegrityReport(boolean ok, int accountsChecked, int entriesChecked,
                              List<ProjectionMismatch> projectionMismatches, List<EntryId> unbalancedEntries) {

    public IntegrityReport {
        projectionMismatches = List.copyOf(Objects.requireNonNull(projectionMismatches, "projectionMismatches"));
        unbalancedEntries = List.copyOf(Objects.requireNonNull(unbalancedEntries, "unbalancedEntries"));
    }

    public static IntegrityReport ok(int accountsChecked, int entriesChecked) {
        return new IntegrityReport(true, accountsChecked, entriesChecked, List.of(), List.of());
    }

    public static IntegrityReport broken(int accountsChecked, int entriesChecked,
                                         List<ProjectionMismatch> projectionMismatches,
                                         List<EntryId> unbalancedEntries) {
        return new IntegrityReport(false, accountsChecked, entriesChecked, projectionMismatches, unbalancedEntries);
    }

    /** A projection row that no longer matches the sums recomputed from the postings. */
    public record ProjectionMismatch(AccountId accountId, CurrencyCode currency,
                                     long projectedPosted, long projectedPending, long projectedEncumbered,
                                     long recomputedPosted, long recomputedPending, long recomputedEncumbered) {}
}
