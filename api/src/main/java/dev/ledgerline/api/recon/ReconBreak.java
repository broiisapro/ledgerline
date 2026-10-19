package dev.ledgerline.api.recon;

import dev.ledgerline.core.CurrencyCode;

/**
 * One reconciliation break with both sides (FR-1.24). The settlement side describes the file record
 * (null for {@code MISSING_IN_SETTLEMENT}), the ledger side describes the ledger item (null for
 * {@code MISSING_IN_LEDGER}), and {@code entryId} points at the entry the break is about when the
 * ledger has one.
 *
 * <p>{@code settlementGrossMinor} and {@code ledgerGrossMinor} are the two amounts the response and
 * the CSV export show; each is null when that side does not exist.
 */
public record ReconBreak(String id, String runId, ReconBreakType type, String recordType,
                         String processorRef, String idempotencyKey, String ledgerlineObjectId,
                         CurrencyCode currency, Long settlementGrossMinor, Long ledgerGrossMinor,
                         String detail, String entryId) {
}
