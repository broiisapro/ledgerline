package dev.ledgerline.api.processor;

import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.http.SimProperties;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides exactly one {@link ProcessorClient} bean, selected by
 * {@code ledgerline.processor.mode} (default {@code embedded}, decision K17).
 *
 * <p>Embedded mode builds the simulator engine from the {@code processor-sim.*} settings in the
 * api's config and the api's injected {@link Clock}, so business time in embedded mode is the same
 * clock everything else uses. HTTP mode points at the simulator service's {@code /sim/v1}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ProcessorProperties.class, SimProperties.class})
public class ProcessorClientConfig {

    @Bean
    public ProcessorClient processorClient(ProcessorProperties properties, SimProperties simProperties, Clock clock) {
        return switch (properties.mode()) {
            case EMBEDDED -> new EmbeddedProcessorClient(SimulatedProcessorEngine.withBundledTestCards(
                    simProperties.toSimulationConfig(), clock));
            case HTTP -> new HttpProcessorClient(properties.baseUrl(), properties.connectTimeout(),
                    properties.readTimeout());
        };
    }
}
