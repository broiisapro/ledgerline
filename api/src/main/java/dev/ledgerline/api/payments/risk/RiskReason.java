package dev.ledgerline.api.payments.risk;

import java.util.Map;

/** One rule's part in a decision: the values it looked at, the limits, and whether it fired. */
public record RiskReason(String rule, Map<String, Object> inputs, Map<String, Object> thresholds, boolean fired) {
}
