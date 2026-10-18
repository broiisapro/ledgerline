package dev.ledgerline.api.recon;

import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.http.SimProperties;
import java.time.Clock;
import java.time.Instant;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Wires the reconciliation tests' clock and embedded processor: a {@link ReconTestClock} the test
 * moves by hand and a {@link ReconTestProcessorClient} whose engine the test can corrupt. Both are
 * {@code @Primary}, so the application's own clock and processor beans stay present but every
 * business-time read and every processor call goes through the controllable pair.
 */
@TestConfiguration(proxyBeanMethods = false)
public class ReconTestConfiguration {

    /** Noon UTC on the day after the fixture business dates, so past dates are always past. */
    public static final Instant DEFAULT_NOW = Instant.parse("2026-10-17T12:00:00Z");

    @Bean
    @Primary
    public ReconTestClock reconTestClock() {
        return ReconTestClock.at(DEFAULT_NOW);
    }

    @Bean
    @Primary
    public ReconTestProcessorClient reconTestProcessorClient(Clock clock, SimProperties simProperties) {
        return new ReconTestProcessorClient(
                SimulatedProcessorEngine.withBundledTestCards(simProperties.toSimulationConfig(), clock));
    }
}
