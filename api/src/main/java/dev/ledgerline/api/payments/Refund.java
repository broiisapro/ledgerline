package dev.ledgerline.api.payments;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.util.Objects;

/**
 * One refund row (FR-1.15). {@code status} is {@code pending} from creation until the refund's
 * settlement record matches (reconciliation moves it to {@code succeeded}), or {@code failed} when
 * the processor declines it; {@code entryId} is the PENDING refund entry and {@code failureCode}
 * says why a declined refund failed.
 */
public record Refund(String id, MerchantId merchantId, String paymentIntentId, long amountMinor,
                     CurrencyCode currency, String reason, String status, String processorRef, String entryId,
                     String settlementEntryId, String failureCode, Instant createdAt) {

    public Refund {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(paymentIntentId, "paymentIntentId");
        Objects.requireNonNull(currency, "currency");
        reason = reason == null ? "" : reason;
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
