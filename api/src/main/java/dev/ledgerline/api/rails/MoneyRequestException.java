package dev.ledgerline.api.rails;

import java.util.List;

/** A money request call the API refuses; the web layer turns each {@link Kind} into a problem document. */
public final class MoneyRequestException extends RuntimeException {

    public enum Kind {
        INVALID_REQUEST,
        /** The request's status doesn't allow the action. */
        INVALID_STATE_TRANSITION,
        /** The rail didn't say what happened. The same call can be repeated safely. */
        RAIL_UNAVAILABLE
    }

    private final Kind kind;
    private final MoneyRequestStatus currentStatus;

    private MoneyRequestException(Kind kind, String message, MoneyRequestStatus currentStatus, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.currentStatus = currentStatus;
    }

    public static MoneyRequestException invalidRequest(String detail) {
        return new MoneyRequestException(Kind.INVALID_REQUEST, detail, null, null);
    }

    public static MoneyRequestException notAllowedIn(MoneyRequestStatus status) {
        return new MoneyRequestException(Kind.INVALID_STATE_TRANSITION,
                "The money request is already " + status.wireName() + ".", status, null);
    }

    public static MoneyRequestException noTransferIn(MoneyRequestStatus status) {
        return new MoneyRequestException(Kind.INVALID_STATE_TRANSITION,
                "Only an accepted money request has a transfer; this one is " + status.wireName() + ".", status,
                null);
    }

    public static MoneyRequestException notOnTheRailYet() {
        return new MoneyRequestException(Kind.INVALID_STATE_TRANSITION,
                "The money request has not reached the bank rail yet.", MoneyRequestStatus.REQUESTED, null);
    }

    public static MoneyRequestException railUnavailable(Throwable cause) {
        return new MoneyRequestException(Kind.RAIL_UNAVAILABLE,
                "The bank rail did not answer, so nothing was changed here. Send the same request again.", null,
                cause);
    }

    public Kind kind() {
        return kind;
    }

    /** Only on {@link Kind#INVALID_STATE_TRANSITION}. */
    public String currentState() {
        return currentStatus.wireName();
    }

    /** What a merchant could still do; accepting, declining and expiring aren't theirs to choose. */
    public List<String> allowedActions() {
        return MoneyRequestStateMachine.allowedActions(currentStatus).contains(MoneyRequestAction.CANCEL)
                ? List.of("cancel") : List.of();
    }
}
