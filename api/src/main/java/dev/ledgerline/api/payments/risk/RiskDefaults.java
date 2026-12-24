package dev.ledgerline.api.payments.risk;

import java.util.Optional;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * The risk beans used when the application declares no others. It is an auto-configuration so that
 * it is read last, after every bean that could take its place.
 */
@AutoConfiguration
public class RiskDefaults {

    @Bean
    @ConditionalOnMissingBean
    RiskGate allowAllRiskGate() {
        return new AllowAllRiskGate();
    }

    /** No decisions, because nothing stores any. */
    @Bean
    @ConditionalOnMissingBean
    RiskDecisions noRiskDecisions() {
        return (merchantId, intentId) -> Optional.empty();
    }
}
