package dev.ledgerline.sim.http;

import dev.ledgerline.sim.ProcessorEngine;
import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.TestCardAllowlist;
import dev.ledgerline.sim.rail.RailEngine;
import dev.ledgerline.sim.rail.SimulatedRailEngine;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the plain engine library into the {@code SimHttpApp} Spring context. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SimProperties.class)
public class SimHttpConfiguration {

    @Bean
    public TestCardAllowlist testCardAllowlist() {
        return TestCardAllowlist.fromClasspath();
    }

    @Bean
    public ProcessorEngine processorEngine(SimProperties properties, Clock clock, TestCardAllowlist allowlist) {
        return new SimulatedProcessorEngine(properties.toSimulationConfig(), clock, allowlist);
    }

    /** Shares the processor's fault settings, so {@code PUT /sim/v1/faults} covers the rail too. */
    @Bean
    public RailEngine railEngine(Clock clock, ProcessorEngine processorEngine) {
        return new SimulatedRailEngine(clock, processorEngine::faults);
    }
}
