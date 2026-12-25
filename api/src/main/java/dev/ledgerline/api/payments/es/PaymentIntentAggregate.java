package dev.ledgerline.api.payments.es;

import dev.ledgerline.api.payments.ReviewStatus;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorOutcome;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import dev.ledgerline.core.Transition;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The state of one payment, built from its events alone: the same events always give the same
 * state, and its accessors are the columns of {@code payment_intents}.
 *
 * <p>An aggregate never changes. {@link #apply} returns the next one, or throws
 * {@link IllegalPaymentEventException} when the event can't happen now. Which status may follow
 * which is decided by {@link PaymentIntentStateMachine} only; this class adds the rules about
 * amounts, reviews and refunds that a status doesn't show.
 */
public final class PaymentIntentAggregate {

    private static final PaymentIntentAggregate EMPTY = new PaymentIntentAggregate();

    // Written only on the copy that apply() has not returned yet.
    private String id;
    private long seq;
    private String merchantId;
    private long amountMinor;
    private CurrencyCode currency;
    private String description;
    private Map<String, String> metadata;
    private PiState status;
    private String pmBrand;
    private String pmLast4;
    private Integer pmExpMonth;
    private Integer pmExpYear;
    private String failureCode;
    private ReviewStatus reviewStatus;
    private ProcessorOutcome processorOutcome;
    private Long feeMinor;
    private long amountCapturedMinor;
    private long amountRefundedMinor;
    private Map<String, Long> openRefunds = Map.of();
    private PiState statusBeforeDispute;
    private String captureEntryId;
    private String settlementEntryId;
    private long version;
    private Instant createdAt;
    private Instant updatedAt;

    private PaymentIntentAggregate() {
    }

    private PaymentIntentAggregate(PaymentIntentAggregate from) {
        id = from.id;
        seq = from.seq;
        merchantId = from.merchantId;
        amountMinor = from.amountMinor;
        currency = from.currency;
        description = from.description;
        metadata = from.metadata;
        status = from.status;
        pmBrand = from.pmBrand;
        pmLast4 = from.pmLast4;
        pmExpMonth = from.pmExpMonth;
        pmExpYear = from.pmExpYear;
        failureCode = from.failureCode;
        reviewStatus = from.reviewStatus;
        processorOutcome = from.processorOutcome;
        feeMinor = from.feeMinor;
        amountCapturedMinor = from.amountCapturedMinor;
        amountRefundedMinor = from.amountRefundedMinor;
        openRefunds = from.openRefunds;
        statusBeforeDispute = from.statusBeforeDispute;
        captureEntryId = from.captureEntryId;
        settlementEntryId = from.settlementEntryId;
        version = from.version;
        createdAt = from.createdAt;
        updatedAt = from.updatedAt;
    }

    /** A payment nothing has happened to yet. Only {@link PaymentIntentEvent.Created} can follow. */
    public static PaymentIntentAggregate empty() {
        return EMPTY;
    }

    /** The state after all of a payment's events, given in the order of their numbers. */
    public static PaymentIntentAggregate replay(Iterable<SequencedEvent> events) {
        PaymentIntentAggregate state = EMPTY;
        for (SequencedEvent event : events) {
            state = state.apply(event);
        }
        return state;
    }

    /**
     * The state after {@code next}.
     *
     * @throws IllegalPaymentEventException when it isn't the next number of this payment, or can't
     *     happen in the current state
     */
    public PaymentIntentAggregate apply(SequencedEvent next) {
        Objects.requireNonNull(next, "next");
        require(id == null || id.equals(next.intentId()), "the event belongs to " + next.intentId());
        require(next.seq() == seq + 1, "event " + next.seq() + " can't follow event " + seq);
        require((status == null) == (next.event() instanceof PaymentIntentEvent.Created),
                status == null ? "the first event must create the payment" : "the payment was already created");
        PaymentIntentAggregate state = new PaymentIntentAggregate(this);
        state.id = next.intentId();
        state.seq = next.seq();
        state.on(next.event(), next.occurredAt());
        return state;
    }

    private void on(PaymentIntentEvent event, Instant at) {
        switch (event) {
            case PaymentIntentEvent.Created e -> {
                merchantId = e.merchantId();
                amountMinor = e.amountMinor();
                currency = e.currency();
                description = e.description();
                metadata = e.metadata();
                status = PiState.REQUIRES_PAYMENT_METHOD;
                createdAt = at;
                updatedAt = at;
            }
            case PaymentIntentEvent.Confirmed e -> {
                move(PiAction.CONFIRM);
                pmBrand = e.pmBrand();
                pmLast4 = e.pmLast4();
                pmExpMonth = e.pmExpMonth();
                pmExpYear = e.pmExpYear();
                changed(at);
            }
            case PaymentIntentEvent.Canceled _ -> {
                move(PiAction.CANCEL);
                changed(at);
            }
            case PaymentIntentEvent.HeldForReview _ -> {
                requireProcessing();
                requireNeitherReviewedNorCharged();
                reviewStatus = ReviewStatus.PENDING;
                changed(at);
            }
            case PaymentIntentEvent.ReviewApproved _ -> {
                requireProcessing();
                require(reviewStatus == ReviewStatus.PENDING, "the payment is not waiting for a review");
                reviewStatus = ReviewStatus.APPROVED;
                changed(at);
            }
            case PaymentIntentEvent.ReviewRejected e -> {
                require(reviewStatus == ReviewStatus.PENDING, "the payment is not waiting for a review");
                move(PiAction.FAIL);
                reviewStatus = ReviewStatus.REJECTED;
                failureCode = e.failureCode();
                changed(at);
            }
            case PaymentIntentEvent.Blocked e -> {
                requireNeitherReviewedNorCharged();
                move(PiAction.FAIL);
                failureCode = e.failureCode();
                changed(at);
            }
            case PaymentIntentEvent.ChargeApproved e -> {
                requireNotWaitingForReview();
                move(PiAction.SUCCEED);
                processorOutcome = ProcessorOutcome.APPROVED;
                feeMinor = e.feeMinor();
                amountCapturedMinor = e.amountCapturedMinor();
                captureEntryId = e.captureEntryId();
                changed(at);
            }
            case PaymentIntentEvent.ChargeDeclined e -> {
                requireNotWaitingForReview();
                move(PiAction.FAIL);
                processorOutcome = ProcessorOutcome.DECLINED;
                failureCode = e.failureCode();
                changed(at);
            }
            case PaymentIntentEvent.ChargeUnknown _ -> {
                requireProcessing();
                requireNotWaitingForReview();
                processorOutcome = ProcessorOutcome.UNKNOWN;
                changed(at);
            }
            case PaymentIntentEvent.RefundReserved e -> {
                require(canBeRefunded(), "a payment in " + status.wireName() + " can't be refunded");
                require(e.amountMinor() > 0 && e.amountMinor() <= refundableMinor(),
                        "can't reserve " + e.amountMinor() + " of the " + refundableMinor() + " left to refund");
                require(!openRefunds.containsKey(e.refundId()), "refund " + e.refundId() + " is already open");
                Map<String, Long> open = new HashMap<>(openRefunds);
                open.put(e.refundId(), e.amountMinor());
                openRefunds = Map.copyOf(open);
                amountRefundedMinor += e.amountMinor();
                changed(at);
            }
            // Both answers to a refund are legal in any status: the payment can be disputed while the
            // processor still works on it, and by then the money may already be on its way back.
            case PaymentIntentEvent.RefundSucceeded e -> {
                closeRefund(e.refundId());
                if (canBeRefunded()) {
                    move(refundedInFull() ? PiAction.REFUND_FULL : PiAction.REFUND_PARTIAL);
                } else if (status == PiState.DISPUTED) {
                    statusBeforeDispute = PiState.PARTIALLY_REFUNDED;
                }
                changed(at);
            }
            case PaymentIntentEvent.RefundReleased e -> {
                amountRefundedMinor -= closeRefund(e.refundId());
                changed(at);
            }
            case PaymentIntentEvent.DisputeOpened _ -> {
                PiState before = status;
                move(PiAction.DISPUTE_OPENED);
                statusBeforeDispute = before;
                changed(at);
            }
            case PaymentIntentEvent.DisputeWon _ -> {
                move(PiAction.DISPUTE_WON);
                if (status == PiState.PARTIALLY_REFUNDED && refundedInFull()) {
                    move(PiAction.REFUND_FULL);
                }
                changed(at);
            }
            case PaymentIntentEvent.DisputeLost _ -> {
                move(PiAction.DISPUTE_LOST);
                changed(at);
            }
            // Settling is bookkeeping: it has never counted as a change of the payment itself.
            case PaymentIntentEvent.Settled e -> {
                require(captureEntryId != null, "nothing was captured that could settle");
                require(settlementEntryId == null, "the payment has already settled");
                settlementEntryId = e.settlementEntryId();
            }
            case PaymentIntentEvent.Imported e -> {
                require(reachable(e.status()), "no way leads from " + status.wireName() + " to "
                        + e.status().wireName());
                require(e.version() >= version, "version " + e.version() + " is older than " + version);
                status = e.status();
                pmBrand = e.pmBrand();
                pmLast4 = e.pmLast4();
                pmExpMonth = e.pmExpMonth();
                pmExpYear = e.pmExpYear();
                failureCode = e.failureCode();
                reviewStatus = e.reviewStatus();
                processorOutcome = e.processorOutcome();
                feeMinor = e.feeMinor();
                amountCapturedMinor = e.amountCapturedMinor();
                amountRefundedMinor = e.amountRefundedMinor();
                openRefunds = e.openRefunds();
                statusBeforeDispute = e.statusBeforeDispute();
                captureEntryId = e.captureEntryId();
                settlementEntryId = e.settlementEntryId();
                version = e.version();
                updatedAt = at;
            }
        }
    }

    private void move(PiAction action) {
        Transition transition = PaymentIntentStateMachine.next(status, action, statusBeforeDispute);
        require(transition instanceof Transition.Allowed,
                action.wireName() + " is not allowed in " + status.wireName());
        status = ((Transition.Allowed) transition).next();
    }

    private void changed(Instant at) {
        version++;
        updatedAt = at;
    }

    private boolean canBeRefunded() {
        return PaymentIntentStateMachine.allowedActions(status).contains(PiAction.REFUND_PARTIAL);
    }

    /** An open refund can still be declined and give its amount back, so it must be answered first. */
    private boolean refundedInFull() {
        return refundableMinor() == 0 && openRefunds.isEmpty();
    }

    /** Takes a refund off the open ones and returns the amount it had reserved. */
    private long closeRefund(String refundId) {
        require(openRefunds.containsKey(refundId), "refund " + refundId + " is not open");
        Map<String, Long> open = new HashMap<>(openRefunds);
        long amount = open.remove(refundId);
        openRefunds = Map.copyOf(open);
        return amount;
    }

    /** Whether any number of legal actions, including none, leads to {@code target}. */
    private boolean reachable(PiState target) {
        Set<PiState> seen = EnumSet.of(status);
        collectReachable(status, statusBeforeDispute, seen);
        return seen.contains(target);
    }

    private static void collectReachable(PiState from, PiState beforeDispute, Set<PiState> seen) {
        for (PiAction action : PaymentIntentStateMachine.allowedActions(from)) {
            if (PaymentIntentStateMachine.next(from, action, beforeDispute) instanceof Transition.Allowed(PiState to)
                    && seen.add(to)) {
                collectReachable(to, action == PiAction.DISPUTE_OPENED ? from : beforeDispute, seen);
            }
        }
    }

    private void requireProcessing() {
        require(status == PiState.PROCESSING, "the payment is " + status.wireName() + ", not processing");
    }

    private void requireNotWaitingForReview() {
        require(reviewStatus != ReviewStatus.PENDING, "the payment is waiting for a review and was never charged");
    }

    private void requireNeitherReviewedNorCharged() {
        require(reviewStatus == null && processorOutcome == null, "the payment is already past the risk check");
    }

    private void require(boolean legal, String problem) {
        if (!legal) {
            throw new IllegalPaymentEventException((id == null ? "new payment" : id) + ": " + problem);
        }
    }

    /** The number of the last event, 0 before the first. */
    public long seq() {
        return seq;
    }

    public String id() {
        return id;
    }

    public String merchantId() {
        return merchantId;
    }

    public long amountMinor() {
        return amountMinor;
    }

    public CurrencyCode currency() {
        return currency;
    }

    public String description() {
        return description;
    }

    public Map<String, String> metadata() {
        return metadata;
    }

    public PiState status() {
        return status;
    }

    public String pmBrand() {
        return pmBrand;
    }

    public String pmLast4() {
        return pmLast4;
    }

    public Integer pmExpMonth() {
        return pmExpMonth;
    }

    public Integer pmExpYear() {
        return pmExpYear;
    }

    public String failureCode() {
        return failureCode;
    }

    public ReviewStatus reviewStatus() {
        return reviewStatus;
    }

    public ProcessorOutcome processorOutcome() {
        return processorOutcome;
    }

    public Long feeMinor() {
        return feeMinor;
    }

    public long amountCapturedMinor() {
        return amountCapturedMinor;
    }

    /** The refunds that succeeded and the ones still open, which have reserved their amount. */
    public long amountRefundedMinor() {
        return amountRefundedMinor;
    }

    /** What is left to refund. */
    public long refundableMinor() {
        return Math.subtractExact(amountCapturedMinor, amountRefundedMinor);
    }

    /** The refunds the processor has not answered yet, with their amounts. Not a column. */
    public Map<String, Long> openRefunds() {
        return openRefunds;
    }

    /** The status a won dispute returns to. It stays after the dispute is over. */
    public PiState statusBeforeDispute() {
        return statusBeforeDispute;
    }

    public String captureEntryId() {
        return captureEntryId;
    }

    public String settlementEntryId() {
        return settlementEntryId;
    }

    /** Goes up by one with every event after the first, except {@link PaymentIntentEvent.Settled}. */
    public long version() {
        return version;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }
}
