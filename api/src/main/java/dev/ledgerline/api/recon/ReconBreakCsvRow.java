package dev.ledgerline.api.recon;

/**
 * One break as the documented CSV export renders it (FR-1.24): the settlement file's columns plus
 * the break classification. A field is null when the side it comes from does not exist
 * ({@code MISSING_IN_LEDGER} has no file row, {@code MISSING_IN_SETTLEMENT} has no ledger row).
 */
public record ReconBreakCsvRow(String breakType, java.time.LocalDate settlementDate, String recordType,
                               String processorRef, String idempotencyKey, String ledgerlineObjectId,
                               String currency, Long grossMinor, Long processorFeeMinor, Long netMinor,
                               String occurredAt) {
}
