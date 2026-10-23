package dev.ledgerline.api.seed;

import dev.ledgerline.api.auth.MerchantProvisioner;
import dev.ledgerline.api.auth.ApiKeyService;
import org.jooq.DSLContext;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import tools.jackson.databind.ObjectMapper;

/**
 * Wires the seed only when {@code ledgerline.seed.mode} is set. A normal API deployment has no seed
 * beans at all; the compose {@code seed} service sets the mode and runs {@link SeedMain} against
 * the same image.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "ledgerline.seed", name = "mode")
@EnableConfigurationProperties(SeedProperties.class)
public class SeedConfiguration {

    @Bean
    SeedApi seedApi(SeedProperties properties, ObjectMapper mapper) {
        return new SeedApi(properties, mapper);
    }

    @Bean
    DemoSeed demoSeed(SeedProperties properties, SeedApi api, DSLContext dsl,
            MerchantProvisioner provisioner, ApiKeyService apiKeys) {
        return new DemoSeed(properties, api, dsl, provisioner, apiKeys);
    }

    @Bean
    SeedRunner seedRunner(SeedProperties properties, DemoSeed demo, ObjectMapper mapper) {
        return new SeedRunner(properties, demo, mapper);
    }
}
