package dev.ledgerline.api.sim;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Registers {@link SimControlProperties} in every configuration, demo mode or not: the
 * {@code TimeConfig} clock bean reads it before any demo-only bean exists.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SimControlProperties.class)
public class SimControlPropertiesConfiguration {
}
