package dev.ledgerline.api.processor;

import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.SimClock;
import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.SimulationConfig;
import java.time.Duration;
import java.time.Instant;

/**
 * The contract, run against the in-process adapter. The engine is built exactly as
 * {@code ProcessorClientConfig} builds it in embedded mode, with a pinned clock and the same short
 * delays the HTTP test config uses.
 */
class EmbeddedProcessorClientTest extends ProcessorClientContractTest {

    private static final Duration SHORT_DELAY = Duration.ofMillis(50);

    private final SimClock clock = SimClock.at(Instant.parse("2026-10-17T12:00:00Z"));
    private final ProcessorClient client = new EmbeddedProcessorClient(
            SimulatedProcessorEngine.withBundledTestCards(
                    new SimulationConfig(FaultInjection.clean(20261017L), SimulationConfig.Fees.defaults(),
                            new SimulationConfig.Delays(SHORT_DELAY, SHORT_DELAY, SHORT_DELAY, SHORT_DELAY)),
                    clock));

    @Override
    protected ProcessorClient client() {
        return client;
    }

    @Override
    protected void advanceClock(Duration amount) {
        clock.advance(amount);
    }
}
