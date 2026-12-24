package dev.ledgerline.api.payments.risk;

import java.util.List;

/**
 * A {@link RiskGate}'s answer.
 *
 * @param decisionId the stored decision, or null when the gate stores none
 */
public record RiskVerdict(Action action, int score, List<RiskReason> reasons, String decisionId) {

    public enum Action {
        /** Charge it. */
        ALLOW,
        /** Hold it until a person approves or rejects it. */
        REVIEW,
        /** Fail it without asking the processor. */
        BLOCK
    }

    public RiskVerdict {
        reasons = List.copyOf(reasons);
    }
}
