package dev.ledgerline.api.risk;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.payments.risk.RiskDecisionView;
import dev.ledgerline.api.payments.risk.RiskDecisions;
import dev.ledgerline.api.payments.risk.RiskReason;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** The stored decisions in the form the payment timeline shows. */
class StoredRiskDecisions implements RiskDecisions {

    private final RiskDecisionStore decisions;

    StoredRiskDecisions(RiskDecisionStore decisions) {
        this.decisions = Objects.requireNonNull(decisions, "decisions");
    }

    @Override
    public Optional<RiskDecisionView> forIntent(String merchantId, String intentId) {
        return decisions.latest(new MerchantId(merchantId), intentId)
                .map(decision -> new RiskDecisionView(decision.id(), decision.assessment().action().name(),
                        decision.assessment().score(), reasons(decision.assessment()), decision.decidedAt()));
    }

    static List<RiskReason> reasons(RiskAssessment assessment) {
        return assessment.findings().stream()
                .map(finding -> new RiskReason(finding.rule(), finding.inputs(), finding.thresholds(),
                        finding.fired()))
                .toList();
    }
}
