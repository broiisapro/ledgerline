package dev.ledgerline.api.web.recon;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.recon.ReconBreak;
import dev.ledgerline.api.recon.ReconBreakType;

/**
 * The contract's {@code ReconciliationBreak}: both sides of one break, flattened. A missing side
 * leaves its amount null; {@code entryId} points at the entry the break is about when the ledger
 * has one.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReconciliationBreakResponse(String id, String runId, ReconBreakType type, String recordType,
                                          String processorRef, String idempotencyKey, String ledgerlineObjectId,
                                          String currency, Long settlementGrossMinor, Long ledgerGrossMinor,
                                          String detail, String entryId) {

    public static ReconciliationBreakResponse from(ReconBreak break_) {
        return new ReconciliationBreakResponse(break_.id(), break_.runId(), break_.type(), break_.recordType(),
                break_.processorRef(), break_.idempotencyKey(), break_.ledgerlineObjectId(),
                break_.currency() == null ? null : break_.currency().name(), break_.settlementGrossMinor(),
                break_.ledgerGrossMinor(), break_.detail(), break_.entryId());
    }
}
