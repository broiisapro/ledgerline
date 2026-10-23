package dev.ledgerline.api.web.payments;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.payments.Refund;
import java.time.Instant;

/**
 * The contract's {@code Refund}: the canonical (LATEST) representation. {@code status} becomes
 * {@code succeeded} when the processor approves the refund (decision K38), {@code failed} with a
 * {@code failure_code} when it declines, and stays {@code pending} while the outcome is unknown.
 * Reconciliation only moves the refund's entry from PENDING to POSTED.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RefundResponse(String id, String paymentIntent, long amountMinor, String currency, String status,
                             String reason, String entryId, String failureCode, Instant createdAt) {

    public static RefundResponse from(Refund refund) {
        return new RefundResponse(refund.id(), refund.paymentIntentId(), refund.amountMinor(),
                refund.currency().name(), refund.status(), refund.reason(), refund.entryId(),
                refund.failureCode(), refund.createdAt());
    }
}
