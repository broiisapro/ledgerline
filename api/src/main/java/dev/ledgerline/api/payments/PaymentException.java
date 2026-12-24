package dev.ledgerline.api.payments;

import dev.ledgerline.core.PaymentIntentStateMachine;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PiState;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A payment-flow rejection that maps to a contract problem code. The web layer turns each
 * {@link Kind} into the matching {@code problem+json} response, and an illegal state transition
 * additionally carries the current state and the actions that would have been allowed (FR-1.10).
 */
public class PaymentException extends RuntimeException {

    public enum Kind {
        /** A payment method that is neither a documented token nor an allowlisted test PAN. */
        TEST_MODE_ONLY,
        /** The action is not legal from the intent's current state. */
        INVALID_STATE_TRANSITION,
        /** The cumulative refunded amount would exceed the captured amount (FR-1.15). */
        REFUND_EXCEEDS_CAPTURED,
        /** The merchant's available balance does not cover the refund (FR-1.6, FR-1.15). */
        INSUFFICIENT_FUNDS,
        /** The request is malformed for this operation. */
        INVALID_REQUEST
    }

    private final Kind kind;
    private final String currentState;
    private final List<String> allowedActions;

    private PaymentException(Kind kind, String message, PiState currentState, Set<PiAction> allowedActions) {
        super(message);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.currentState = currentState == null ? null : currentState.wireName();
        // sorted by enum order, so the 409 body lists the actions in the transition table's order
        // and two identical requests can never disagree about it
        this.allowedActions = allowedActions == null
                ? List.of()
                : allowedActions.stream()
                        .sorted(java.util.Comparator.comparingInt(PiAction::ordinal))
                        .map(PiAction::wireName)
                        .toList();
    }

    public Kind kind() {
        return kind;
    }

    /** The intent's state when the transition was rejected; only on {@code INVALID_STATE_TRANSITION}. */
    public String currentState() {
        return currentState;
    }

    /** The actions that are legal from the current state; only on {@code INVALID_STATE_TRANSITION}. */
    public List<String> allowedActions() {
        return allowedActions;
    }

    public static PaymentException testModeOnly() {
        return new PaymentException(Kind.TEST_MODE_ONLY,
                "Ledgerline is a simulation: only documented test cards and tokens are accepted.", null, null);
    }

    public static PaymentException invalidStateTransition(PiState currentState, Set<PiAction> allowedActions) {
        return new PaymentException(Kind.INVALID_STATE_TRANSITION,
                "The intent is " + currentState.wireName() + "; that action is not allowed from this state.",
                currentState, allowedActions);
    }

    public static PaymentException notAwaitingReview(PiState currentState, ReviewStatus review) {
        return new PaymentException(Kind.INVALID_STATE_TRANSITION,
                review == null
                        ? "The payment was not held for review."
                        : "The payment was already " + review.wireName() + ".",
                currentState, PaymentIntentStateMachine.allowedActions(currentState));
    }

    public static PaymentException refundExceedsCaptured(long requested, String intentId,
            long captured, long alreadyRefunded) {
        long over = alreadyRefunded + requested - captured;
        return new PaymentException(Kind.REFUND_EXCEEDS_CAPTURED,
                "Refunding " + requested + " minor units would exceed " + intentId + " captured amount by "
                        + over + " minor units.",
                null, null);
    }

    public static PaymentException insufficientFunds() {
        return new PaymentException(Kind.INSUFFICIENT_FUNDS,
                "The merchant's available balance does not cover this refund.", null, null);
    }

    public static PaymentException invalidRequest(String detail) {
        return new PaymentException(Kind.INVALID_REQUEST, detail, null, null);
    }
}
