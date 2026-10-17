package dev.ledgerline.core;

import java.util.Objects;
import java.util.Set;

/**
 * The payment intent transition table (FR-1.10). The table is total: every (state, action) pair
 * resolves to either {@link Transition.Allowed} or {@link Transition.Illegal}, and an exhaustive
 * unit test proves it.
 *
 * <pre>
 *   requires_payment_method -> confirm -> processing
 *   requires_payment_method -> cancel  -> canceled
 *   processing              -> succeed -> succeeded
 *   processing              -> fail    -> failed
 *   succeeded               -> refund_partial -> partially_refunded
 *   succeeded               -> refund_full    -> refunded
 *   succeeded               -> dispute_opened -> disputed
 *   partially_refunded      -> refund_partial -> partially_refunded
 *   partially_refunded      -> refund_full    -> refunded
 *   partially_refunded      -> dispute_opened -> disputed
 *   disputed                -> dispute_won  -> the state the intent had before the dispute
 *   disputed                -> dispute_lost -> dispute_lost (terminal)
 * </pre>
 *
 * <p>{@code failed}, {@code canceled}, {@code refunded} and {@code dispute_lost} are terminal.
 *
 * <p><strong>Dispute wins.</strong> {@code dispute_won} is the one action whose target is not a
 * function of the current state alone: FR-1.10 says the intent "returns to its prior state", which
 * the intent row stores in {@code status_before_dispute}. The two-argument {@link #next(PiState,
 * PiAction)} therefore reports it as not resolvable, while {@link #next(PiState, PiAction, PiState)}
 * is the form the payments flow uses.
 */
public final class PaymentIntentStateMachine {

    private static final Set<PiAction> NO_ACTIONS = Set.of();

    private PaymentIntentStateMachine() {
    }

    /**
     * Table lookup for every transition that depends only on the current state.
     *
     * <p>For {@code disputed + dispute_won} there is no answer without the intent's
     * {@code status_before_dispute}; use {@link #next(PiState, PiAction, PiState)}.
     */
    public static Transition next(PiState state, PiAction action) {
        return resolve(state, action, null);
    }

    /**
     * Table lookup that also resolves {@code dispute_won} against the state the intent was in
     * before the dispute ({@code status_before_dispute}, FR-1.10). For every other pair the third
     * argument is ignored.
     */
    public static Transition next(PiState state, PiAction action, PiState statusBeforeDispute) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(action, "action");
        return resolve(state, action, statusBeforeDispute);
    }

    /** The actions that are legal in {@code state}; empty for the terminal states. */
    public static Set<PiAction> allowedActions(PiState state) {
        Objects.requireNonNull(state, "state");
        return switch (state) {
            case REQUIRES_PAYMENT_METHOD -> Set.of(PiAction.CONFIRM, PiAction.CANCEL);
            case PROCESSING -> Set.of(PiAction.SUCCEED, PiAction.FAIL);
            case SUCCEEDED -> Set.of(PiAction.REFUND_PARTIAL, PiAction.REFUND_FULL, PiAction.DISPUTE_OPENED);
            case PARTIALLY_REFUNDED -> Set.of(PiAction.REFUND_PARTIAL, PiAction.REFUND_FULL, PiAction.DISPUTE_OPENED);
            case DISPUTED -> Set.of(PiAction.DISPUTE_WON, PiAction.DISPUTE_LOST);
            case FAILED, CANCELED, REFUNDED, DISPUTE_LOST -> NO_ACTIONS;
        };
    }

    /** The state a dispute win restores; only a settled intent can be disputed (FR-1.10). */
    public static boolean canRestoreAfterDispute(PiState statusBeforeDispute) {
        return statusBeforeDispute == PiState.SUCCEEDED || statusBeforeDispute == PiState.PARTIALLY_REFUNDED;
    }

    private static Transition resolve(PiState state, PiAction action, PiState statusBeforeDispute) {
        return switch (state) {
            case REQUIRES_PAYMENT_METHOD -> switch (action) {
                case CONFIRM -> new Transition.Allowed(PiState.PROCESSING);
                case CANCEL -> new Transition.Allowed(PiState.CANCELED);
                default -> illegal(state);
            };
            case PROCESSING -> switch (action) {
                case SUCCEED -> new Transition.Allowed(PiState.SUCCEEDED);
                case FAIL -> new Transition.Allowed(PiState.FAILED);
                default -> illegal(state);
            };
            case SUCCEEDED -> switch (action) {
                case REFUND_PARTIAL -> new Transition.Allowed(PiState.PARTIALLY_REFUNDED);
                case REFUND_FULL -> new Transition.Allowed(PiState.REFUNDED);
                case DISPUTE_OPENED -> new Transition.Allowed(PiState.DISPUTED);
                default -> illegal(state);
            };
            case PARTIALLY_REFUNDED -> switch (action) {
                case REFUND_PARTIAL -> new Transition.Allowed(PiState.PARTIALLY_REFUNDED);
                case REFUND_FULL -> new Transition.Allowed(PiState.REFUNDED);
                case DISPUTE_OPENED -> new Transition.Allowed(PiState.DISPUTED);
                default -> illegal(state);
            };
            case DISPUTED -> switch (action) {
                case DISPUTE_WON -> canRestoreAfterDispute(statusBeforeDispute)
                        ? new Transition.Allowed(statusBeforeDispute)
                        : illegal(state);
                case DISPUTE_LOST -> new Transition.Allowed(PiState.DISPUTE_LOST);
                default -> illegal(state);
            };
            case FAILED, CANCELED, REFUNDED, DISPUTE_LOST -> illegal(state);
        };
    }

    private static Transition illegal(PiState state) {
        return new Transition.Illegal(allowedActions(state));
    }
}
