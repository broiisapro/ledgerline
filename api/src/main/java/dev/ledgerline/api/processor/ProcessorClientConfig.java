package dev.ledgerline.api.processor;

import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.http.SimProperties;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides exactly one {@link ProcessorClient} bean, selected by
 * {@code ledgerline.processor.mode} (default {@code embedded}, decision K17), plus the
 * {@link EmbeddedProcessorEngine} accessor while that mode is on.
 *
 * <p>Embedded mode builds the simulator engine from the {@code processor-sim.*} settings in the
 * api's config and the api's injected {@link Clock}, so business time in embedded mode is the same
 * clock everything else uses. The accessor is the engine bean itself: the adapter wraps that
 * instance, so demo-mode fault control reaches the very engine every processor call uses
 * (issue #124). HTTP mode points at the simulator service's {@code /sim/v1} and exposes no engine.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ProcessorProperties.class, SimProperties.class})
public class ProcessorClientConfig {

    /**
     * The in-process engine, only while embedded mode is selected. A property default of
     * {@code embedded} means the bean also exists when the key is absent.
     */
    @Bean
    @ConditionalOnProperty(prefix = "ledgerline.processor", name = "mode", havingValue = "embedded",
            matchIfMissing = true)
    public EmbeddedProcessorEngine embeddedProcessorEngine(SimProperties simProperties, Clock clock) {
        return new EmbeddedProcessorEngine(
                SimulatedProcessorEngine.withBundledTestCards(simProperties.toSimulationConfig(), clock), clock);
    }

    @Bean
    public ProcessorClient processorClient(ProcessorProperties properties,
            ObjectProvider<EmbeddedProcessorEngine> embeddedEngine) {
        return switch (properties.mode()) {
            case EMBEDDED -> new EmbeddedProcessorClient(embeddedEngine.getObject().engine());
            case HTTP -> new HttpProcessorClient(properties.baseUrl(), properties.connectTimeout(),
                    properties.readTimeout());
        };
    }
}
