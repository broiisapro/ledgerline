package dev.ledgerline.api.web.ledger;

import dev.ledgerline.core.IntegrityReport;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/** The contract's {@code IntegrityReport}: projections equal the recomputed sums, every entry balanced. */
public record IntegrityReportResponse(boolean ok, OffsetDateTime checkedAt, int accountsChecked, int entriesChecked,
                                      List<Mismatch> mismatches) {

    static IntegrityReportResponse from(IntegrityReport report, OffsetDateTime checkedAt) {
        List<Mismatch> mismatches = new ArrayList<>();
        for (IntegrityReport.ProjectionMismatch mismatch : report.projectionMismatches()) {
            boolean missingProjection = mismatch.projectedPosted() == 0 && mismatch.projectedPending() == 0
                    && mismatch.projectedEncumbered() == 0
                    && (mismatch.recomputedPosted() != 0 || mismatch.recomputedPending() != 0
                            || mismatch.recomputedEncumbered() != 0);
            mismatches.add(new Mismatch(mismatch.accountId().value(),
                    missingProjection ? "missing_projection" : "projection_mismatch",
                    "Projection posted_minor is " + mismatch.projectedPosted() + " but postings recompute to "
                            + mismatch.recomputedPosted() + ".",
                    mismatch.recomputedPosted(), mismatch.projectedPosted()));
        }
        return new IntegrityReportResponse(report.ok(), checkedAt, report.accountsChecked(), report.entriesChecked(),
                List.copyOf(mismatches));
    }

    /** The contract's {@code IntegrityMismatch}. */
    public record Mismatch(String accountId, String kind, String detail, Long expectedMinor, Long actualMinor) {
    }
}
