package dev.ledgerline.api.risk;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.payments.risk.AllowAllRiskGate;
import dev.ledgerline.api.payments.risk.RiskDecisions;
import dev.ledgerline.api.payments.risk.RiskDefaults;
import dev.ledgerline.api.payments.risk.RiskGate;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Puts the rules in front of every payment. It is read after the application's own beans, so a test
 * can still declare another gate, and before the defaults, so those are left out.
 */
@AutoConfiguration(before = RiskDefaults.class)
public class RiskEngineConfiguration {

    @Bean
    @ConditionalOnMissingBean
    RiskGate riskGate(RiskProperties properties, RiskRulesFile active, RiskFeatureReader features,
                      RiskDecisionStore decisions, PlatformTransactionManager transactions, IdGenerator ids,
                      Clock clock) {
        return properties.enabled()
                ? new RiskEngine(active.rules(), features, decisions, transactions, ids, clock)
                : new AllowAllRiskGate();
    }

    /** Also when the check is off: decisions made before it was switched off stay visible. */
    @Bean
    @ConditionalOnMissingBean
    RiskDecisions riskDecisions(RiskDecisionStore decisions) {
        return new StoredRiskDecisions(decisions);
    }
}
