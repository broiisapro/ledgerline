package dev.ledgerline.api.web.payments;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.payments.PaymentIntent;
import java.time.Instant;
import java.util.Map;

/**
 * The contract's {@code PaymentIntent}: the canonical (LATEST) representation. The versioning layer
 * renders it down to the request's {@code Ledgerline-Version} (FR-1.21), so the 2026-11-01 form's
 * {@code amount_refunded_minor} and Unix timestamps are produced from exactly this object.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentIntentResponse(String id, String merchantId, long amountMinor, String currency,
                                    String description, String state, String failureCode,
                                    String reviewStatus,
                                    PaymentMethodResponse paymentMethod, String processorRef,
                                    RefundSummaryResponse refunds, Map<String, String> metadata,
                                    Instant createdAt, Instant updatedAt) {

    /** The contract's {@code PaymentMethod}: the reduced card, never a number. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PaymentMethodResponse(String brand, String last4, Integer expMonth, Integer expYear) {
    }

    /** The contract's {@code RefundSummary}: cumulative refund progress. */
    public record RefundSummaryResponse(long totalMinor, long count) {
    }

    public static PaymentIntentResponse from(PaymentIntent intent) {
        return new PaymentIntentResponse(intent.id(), intent.merchantId().value(), intent.amountMinor(),
                intent.currency().name(), intent.description(), intent.state().wireName(), intent.failureCode(),
                intent.reviewStatus() == null ? null : intent.reviewStatus().wireName(),
                intent.hasPaymentMethod()
                        ? new PaymentMethodResponse(intent.pmBrand(), intent.pmLast4(), intent.pmExpMonth(),
                                intent.pmExpYear())
                        : null,
                intent.processorRef(),
                new RefundSummaryResponse(intent.amountRefundedMinor(), intent.refundCount()),
                intent.metadata(), intent.createdAt(), intent.updatedAt());
    }
}
