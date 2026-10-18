package dev.ledgerline.api.sim;

import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.processor.ProcessorProperties;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Demo mode's beans (FR-1.29): everything behind {@code /sim-control/*} exists only while
 * {@code ledgerline.sim.enabled} (bound from {@code LEDGERLINE_DEMO_MODE}) is true, so a normal
 * deployment has no demo surface at all and the paths answer {@code 404}.
 *
 * <p>The console follows the processor mode: embedded mode controls the in-process engine's
 * faults directly, HTTP mode forwards to the simulator service. {@code SettlementRun} is the
 * reconciliation seam: {@code 501} until Epic 05's service lands, then the adapter bean.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "ledgerline.sim", name = "enabled", havingValue = "true")
public class SimControlConfiguration {

    @Bean
    public SettlementRun settlementRun() {
        return date -> {
            throw new UnsupportedOperationException("reconciliation is not implemented yet");
        };
    }

    @Bean
    public SimulatorControlClient simulatorControlClient(ProcessorProperties properties) {
        return new SimulatorControlClient(properties.baseUrl(), properties.connectTimeout(), properties.readTimeout());
    }

    @Bean
    public SimControlService simControlService(Clock clock, ProcessorProperties processor, ProcessorClient client,
            SimulatorControlClient simulator, SettlementRun settlementRun) {
        return switch (processor.mode()) {
            case EMBEDDED -> SimControlService.embedded(clock, client, settlementRun);
            case HTTP -> SimControlService.viaSimulator(clock, simulator, settlementRun);
        };
    }
}
