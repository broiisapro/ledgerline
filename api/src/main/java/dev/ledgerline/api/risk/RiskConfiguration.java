package dev.ledgerline.api.risk;

import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Reads the active rules. They are read when the application starts, also when the check is off, so
 * a broken file stops the start instead of the first payment.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RiskProperties.class)
@ImportAutoConfiguration(RiskEngineConfiguration.class)
public class RiskConfiguration {

    @Bean
    RiskRulesFile riskRules(RiskProperties properties) {
        return RiskRulesLoader.read(properties.rules());
    }
}
