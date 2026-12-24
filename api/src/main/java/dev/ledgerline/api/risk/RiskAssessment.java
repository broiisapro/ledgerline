package dev.ledgerline.api.risk;

import java.util.List;
import java.util.Map;

/**
 * What the rules made of one payment: the action, the score behind it, and one finding per rule
 * whether it fired or not, so a decision can be explained without running it again.
 */
public record RiskAssessment(Action action, int score, List<Finding> findings) {

    public enum Action { ALLOW, REVIEW, BLOCK }

    public RiskAssessment {
        findings = List.copyOf(findings);
    }

    /** One rule's answer, with the values it looked at and the limits it held them against. */
    public record Finding(String rule, int weight, Map<String, Object> inputs, Map<String, Object> thresholds,
                          boolean fired) {
    }
}
