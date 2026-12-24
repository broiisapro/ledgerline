package dev.ledgerline.api.rails;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The money request transition table. Every status and action has an answer.
 *
 * <pre>
 *   requested -> accept  -> accepted
 *   requested -> decline -> declined
 *   requested -> expire  -> expired
 *   requested -> cancel  -> cancelled
 * </pre>
 *
 * <p>The four outcomes are final, so whichever happens first wins. Applying the same outcome again
 * isn't allowed either: a caller that sees an answer twice has to notice, or it would post twice.
 */
public final class MoneyRequestStateMachine {

    private MoneyRequestStateMachine() {
    }

    /** The status {@code action} leads to, or empty if it isn't allowed in {@code status}. */
    public static Optional<MoneyRequestStatus> next(MoneyRequestStatus status, MoneyRequestAction action) {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(action, "action");
        return switch (status) {
            case REQUESTED -> Optional.of(switch (action) {
                case ACCEPT -> MoneyRequestStatus.ACCEPTED;
                case DECLINE -> MoneyRequestStatus.DECLINED;
                case EXPIRE -> MoneyRequestStatus.EXPIRED;
                case CANCEL -> MoneyRequestStatus.CANCELLED;
            });
            case ACCEPTED, DECLINED, EXPIRED, CANCELLED -> Optional.empty();
        };
    }

    /** The actions allowed in {@code status}; none once it is final. */
    public static Set<MoneyRequestAction> allowedActions(MoneyRequestStatus status) {
        Set<MoneyRequestAction> allowed = EnumSet.noneOf(MoneyRequestAction.class);
        for (MoneyRequestAction action : MoneyRequestAction.values()) {
            if (next(status, action).isPresent()) {
                allowed.add(action);
            }
        }
        return allowed;
    }
}
