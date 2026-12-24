package dev.ledgerline.api.payments.es;

import dev.ledgerline.api.payments.ReviewStatus;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorOutcome;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.util.Map;
import java.util.Objects;

/**
 * Something that happened to a payment. Each event carries only what can't be worked out from the
 * events before it, and {@link PaymentIntentAggregate} turns a payment's events into its state.
 *
 * <p>The components of a record are the JSON payload in {@code payment_intent_events}, which can
 * never be changed afterwards. Renaming or removing one makes stored events unreadable.
 */
public sealed interface PaymentIntentEvent {

    /** The payment was created. Nothing in here ever changes again. */
    record Created(String merchantId, long amountMinor, CurrencyCode currency, String description,
                   Map<String, String> metadata) implements PaymentIntentEvent {

        public Created {
            Objects.requireNonNull(merchantId, "merchantId");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(description, "description");
            metadata = Map.copyOf(metadata);
        }
    }

    /** The customer confirmed with this card, of which only the reduced form is ever kept. */
    record Confirmed(String pmBrand, String pmLast4, int pmExpMonth, int pmExpYear) implements PaymentIntentEvent {

        public Confirmed {
            Objects.requireNonNull(pmBrand, "pmBrand");
            Objects.requireNonNull(pmLast4, "pmLast4");
        }
    }

    /** The payment was called off before it was confirmed. */
    record Canceled() implements PaymentIntentEvent {
    }

    /** The risk check wants a person to decide before the processor is asked. */
    record HeldForReview() implements PaymentIntentEvent {
    }

    /** A person let a held payment through. It is charged next. */
    record ReviewApproved() implements PaymentIntentEvent {
    }

    /** A person refused a held payment, which fails it. */
    record ReviewRejected(String failureCode) implements PaymentIntentEvent {

        public ReviewRejected {
            Objects.requireNonNull(failureCode, "failureCode");
        }
    }

    /** The risk check refused the payment without a review. The processor was never asked. */
    record Blocked(String failureCode) implements PaymentIntentEvent {

        public Blocked {
            Objects.requireNonNull(failureCode, "failureCode");
        }
    }

    /** The processor took the money, and the capture entry is in the journal. */
    record ChargeApproved(long feeMinor, long amountCapturedMinor, String captureEntryId)
            implements PaymentIntentEvent {

        public ChargeApproved {
            Objects.requireNonNull(captureEntryId, "captureEntryId");
        }
    }

    /** The processor refused the charge. */
    record ChargeDeclined(String failureCode) implements PaymentIntentEvent {

        public ChargeDeclined {
            Objects.requireNonNull(failureCode, "failureCode");
        }
    }

    /** The processor's answer was lost. Looking the charge up later gives an approval or a decline. */
    record ChargeUnknown() implements PaymentIntentEvent {
    }

    /** A refund was started, and its amount can't be refunded a second time. */
    record RefundReserved(String refundId, long amountMinor) implements PaymentIntentEvent {

        public RefundReserved {
            Objects.requireNonNull(refundId, "refundId");
        }
    }

    /**
     * The processor approved a refund. {@code full} says whether the payment became
     * {@code refunded} or {@code partially_refunded}. It is recorded because the amounts don't
     * always decide it: they can be used up while another refund is still waiting for its answer.
     */
    record RefundSucceeded(String refundId, boolean full) implements PaymentIntentEvent {

        public RefundSucceeded {
            Objects.requireNonNull(refundId, "refundId");
        }
    }

    /** The processor declined a refund, so its amount can be refunded again. */
    record RefundReleased(String refundId) implements PaymentIntentEvent {

        public RefundReleased {
            Objects.requireNonNull(refundId, "refundId");
        }
    }

    /** The cardholder's bank opened a dispute. */
    record DisputeOpened(String disputeId) implements PaymentIntentEvent {

        public DisputeOpened {
            Objects.requireNonNull(disputeId, "disputeId");
        }
    }

    /** The merchant won, and the payment is back where it was before the dispute. */
    record DisputeWon(String disputeId) implements PaymentIntentEvent {

        public DisputeWon {
            Objects.requireNonNull(disputeId, "disputeId");
        }
    }

    /** The merchant lost, which is final. */
    record DisputeLost(String disputeId) implements PaymentIntentEvent {

        public DisputeLost {
            Objects.requireNonNull(disputeId, "disputeId");
        }
    }

    /** Reconciliation matched the charge with the processor's settlement file. */
    record Settled(String settlementEntryId) implements PaymentIntentEvent {

        public Settled {
            Objects.requireNonNull(settlementEntryId, "settlementEntryId");
        }
    }

    /**
     * The state of a payment that changed without its events being recorded. It stands for all the
     * changes since the event before it, whose details are not known, and it is dated by the last
     * of them. Payments from before the event log have one.
     *
     * <p>{@code openRefunds} maps each refund that still waits for the processor to its amount,
     * which {@code amountRefundedMinor} includes.
     */
    record Imported(PiState status, String pmBrand, String pmLast4, Integer pmExpMonth, Integer pmExpYear,
                    String failureCode, ReviewStatus reviewStatus, ProcessorOutcome processorOutcome, Long feeMinor,
                    long amountCapturedMinor, long amountRefundedMinor, PiState statusBeforeDispute,
                    String captureEntryId, String settlementEntryId, long version, Map<String, Long> openRefunds)
            implements PaymentIntentEvent {

        public Imported {
            Objects.requireNonNull(status, "status");
            openRefunds = openRefunds == null ? Map.of() : Map.copyOf(openRefunds);
        }
    }
}
