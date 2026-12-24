package dev.ledgerline.api.payments;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * One payment intent row (FR-1.10, FR-1.11): the mutable state of a card payment, its reduced card
 * metadata (only brand, last four and expiry are ever stored) and the links to the journal entry
 * that captured it.
 *
 * <p>{@code reviewStatus} is null unless the risk check held the payment.
 *
 * <p>{@code feeMinor}, {@code processorRef} and the refund summary are not columns of
 * {@code payment_intents}: the fee and the capture link are on the row, the processor reference
 * lives on the winning {@code processor_attempts} row, and the summary is derived from
 * {@code refunds}; {@link PaymentIntentRows} loads all three.
 */
public record PaymentIntent(String id, MerchantId merchantId, long amountMinor, CurrencyCode currency,
                            String description, PiState state, String failureCode,
                            ReviewStatus reviewStatus,
                            String pmBrand, String pmLast4, Integer pmExpMonth, Integer pmExpYear,
                            String processorRef, Long feeMinor, long amountCapturedMinor,
                            long amountRefundedMinor, long refundCount, String statusBeforeDispute,
                            String captureEntryId, String settlementEntryId, Map<String, String> metadata,
                            long version, Instant createdAt, Instant updatedAt) {

    public PaymentIntent {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(state, "state");
        description = description == null ? "" : description;
        metadata = Map.copyOf(Objects.requireNonNull(metadata, "metadata"));
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    /** True when the intent has a reduced card on file. */
    public boolean hasPaymentMethod() {
        return pmBrand != null;
    }

    /** The amount still refundable: captured minus already approved or in-flight refunds. */
    public long refundableMinor() {
        return Math.subtractExact(amountCapturedMinor, amountRefundedMinor);
    }
}
