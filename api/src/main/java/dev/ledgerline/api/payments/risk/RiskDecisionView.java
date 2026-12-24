package dev.ledgerline.api.payments.risk;

import java.time.Instant;
import java.util.List;

/** One stored decision, as the payment timeline shows it. */
public record RiskDecisionView(String decisionId, String action, int score, List<RiskReason> reasons,
                               Instant decidedAt) {
}
