package dev.ledgerline.api.payments;

import dev.ledgerline.api.payments.risk.RiskDefaults;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@code ledgerline.payments.*} (the recovery worker's schedule, FR-1.14) and brings in the
 * defaults that another module may replace.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentsProperties.class)
@ImportAutoConfiguration({PaymentsDefaults.class, RiskDefaults.class})
public class PaymentsConfiguration {
}
