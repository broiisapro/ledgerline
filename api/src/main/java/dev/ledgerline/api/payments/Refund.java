package dev.ledgerline.api.payments;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.util.Objects;

/**
 * One refund row (FR-1.15, decision K38). {@code status} is {@code pending} from creation until
 * the processor answers: an approval moves it to {@code succeeded} with its PENDING entry (which
 * reconciliation later moves to POSTED without touching the status), a decline moves it to
 * {@code failed} with a {@code failure_code}, and an unknown outcome leaves it {@code pending}
 * until it is resolved. {@code entryId} is the PENDING refund entry.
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
