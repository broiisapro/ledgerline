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
 * @param traffic what {@link RiskTrafficMain} sends and where; nothing else reads it
 */
@ConfigurationProperties(prefix = "ledgerline.risk")
public record RiskProperties(@DefaultValue("true") boolean enabled,
                             @DefaultValue("classpath:risk/rules.yaml") Resource rules,
                             @DefaultValue Traffic traffic) {

    /**
     * @param apiUrl the running API
     * @param seed   the same seed sends the same traffic
     * @param rounds how much of it: about a day and 90 payments each
     */
    public record Traffic(@DefaultValue("http://localhost:8080") String apiUrl, @DefaultValue("20261224") long seed,
                          @DefaultValue("5") int rounds) {
    }
}
