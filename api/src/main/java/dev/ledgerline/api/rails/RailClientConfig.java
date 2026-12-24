package dev.ledgerline.api.rails;

import dev.ledgerline.api.processor.EmbeddedProcessorEngine;
import dev.ledgerline.api.processor.ProcessorProperties;
import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.http.SimProperties;
import dev.ledgerline.sim.rail.SimulatedRailEngine;
import java.time.Clock;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Provides the one {@link RailClient}, chosen by {@link RailProperties}. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({RailProperties.class, ProcessorProperties.class, SimProperties.class})
public class RailClientConfig {

    /**
     * The embedded rail reads the embedded processor's live fault settings, so the demo's fault
     * controls cover both. If only the rail is embedded it keeps the configured starting settings.
     */
    @Bean
    public EmbeddedRailEngine embeddedRailEngine(RailProperties rail, ProcessorProperties processor,
            SimProperties simulator, Clock clock, ObjectProvider<EmbeddedProcessorEngine> embeddedProcessor) {
        if (rail.modeOr(processor.mode()) == ProcessorProperties.Mode.HTTP) {
            return new EmbeddedRailEngine(Optional.empty());
        }
        EmbeddedProcessorEngine shared = embeddedProcessor.getIfAvailable();
        FaultInjection configured = simulator.toSimulationConfig().faults();
        Supplier<FaultInjection> faults = shared == null ? () -> configured : () -> shared.engine().faults();
        return new EmbeddedRailEngine(Optional.of(new SimulatedRailEngine(clock, faults)));
    }

    @Bean
    public RailClient railClient(EmbeddedRailEngine embedded, ProcessorProperties simulator) {
        return embedded.engine().<RailClient>map(EmbeddedRailClient::new).orElseGet(() -> http(simulator));
    }

    /** Demo mode only: a normal deployment can't answer for the payer. */
    @Bean
    @ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
    public SimulatedPayer simulatedPayer(EmbeddedRailEngine embedded, ProcessorProperties simulator) {
        return embedded.engine().map(EmbeddedRailClient::payer).orElseGet(() -> http(simulator).payer());
    }

    private static HttpRailClient http(ProcessorProperties simulator) {
        return new HttpRailClient(simulator.baseUrl(), simulator.connectTimeout(), simulator.readTimeout());
    }
}
