package dev.ledgerline.sim;

import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;

/**
 * One row of the FR-1.23 settlement CSV before it is rendered. The business date is the UTC date of
 * {@code occurredAt} and is not stored separately; {@code netMinor} is always {@code grossMinor −
 * processorFeeMinor} unless the deterministic corruption skewed it.
 */
public record SettlementRow(
        String recordType,
        String processorRef,
        String idempotencyKey,
        String ledgerlineObjectId,
        String merchantRef,
        CurrencyCode currency,
        long grossMinor,
        long processorFeeMinor,
        long netMinor,
        Instant occurredAt) {

    public static SettlementRow of(String recordType, String processorRef, String idempotencyKey,
                            String ledgerlineObjectId, String merchantRef, CurrencyCode currency,
                            long grossMinor, long processorFeeMinor, Instant occurredAt) {
        return new SettlementRow(recordType, processorRef, idempotencyKey, ledgerlineObjectId, merchantRef,
                currency, grossMinor, processorFeeMinor, Math.subtractExact(grossMinor, processorFeeMinor),
                occurredAt);
    }

    SettlementRow withGross(long newGrossMinor) {
        return new SettlementRow(recordType, processorRef, idempotencyKey, ledgerlineObjectId, merchantRef,
                currency, newGrossMinor, processorFeeMinor,
                Math.subtractExact(newGrossMinor, processorFeeMinor), occurredAt);
    }
}
