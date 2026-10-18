package dev.ledgerline.api.web.payments;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.payments.Refund;
import java.time.Instant;

/**
 * The contract's {@code Refund}: the canonical (LATEST) representation. {@code status} is
 * {@code pending} until the settlement record matches, {@code succeeded} after, or {@code failed}
 * with a {@code failure_code} when the processor declined.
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
