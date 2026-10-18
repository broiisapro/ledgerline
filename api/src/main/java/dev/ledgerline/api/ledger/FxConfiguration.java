package dev.ledgerline.api.ledger;

import java.time.Clock;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * Picks the FX rate source of FR-1.9: {@code fixed} (the bundled synthetic table, the default) or
 * {@code boc-valet} (the optional Bank of Canada rates, cached daily and falling back to fixed).
 * The choice is {@code ledgerline.ledger.fx.provider}.
 */
@Configuration(proxyBeanMethods = false)
public class FxConfiguration {

    @Bean
    public FxRateProvider fxRateProvider(@Value("${ledgerline.ledger.fx.provider:fixed}") String provider,
            Clock clock) {
        FixedFxRateProvider fixed = new FixedFxRateProvider();
        return switch (provider.toLowerCase(Locale.ROOT)) {
            case "fixed" -> fixed;
            case "boc-valet" -> new BocValetFxRateProvider(RestClient.create(), clock, fixed);
            default -> throw new IllegalArgumentException("unknown ledgerline.ledger.fx.provider: " + provider
                    + " (expected fixed or boc-valet)");
        };
    }
}
