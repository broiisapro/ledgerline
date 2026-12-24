package dev.ledgerline.api.risk;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.io.Resource;

/**
 * The risk check in front of every payment.
 *
 * @param enabled whether payments are checked at all; when off, every payment is allowed and no
 *                decision is stored
 * @param rules   where the rules are read from at startup
 */
@ConfigurationProperties(prefix = "ledgerline.risk")
public record RiskProperties(@DefaultValue("true") boolean enabled,
                             @DefaultValue("classpath:risk/rules.yaml") Resource rules) {
}
