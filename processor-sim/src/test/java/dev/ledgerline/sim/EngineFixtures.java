package dev.ledgerline.sim;

import dev.ledgerline.sim.SimulationConfig.Delays;
import dev.ledgerline.sim.SimulationConfig.Fees;
import java.time.Clock;
import java.time.Instant;

/** Shared fixtures for the simulator tests: one seed, one start instant, small factories. */
final class EngineFixtures {

    static final long SEED = 20261017L;
    static final Instant T0 = Instant.parse("2026-10-17T12:00:00Z");

    private EngineFixtures() {
    }

    static SimulatedProcessorEngine engine(FaultInjection faults) {
        return engine(faults, SimClock.at(T0));
    }

    static SimulatedProcessorEngine engine(FaultInjection faults, Clock clock) {
        return SimulatedProcessorEngine.withBundledTestCards(config(faults), clock);
    }

    static SimulationConfig config(FaultInjection faults) {
        return new SimulationConfig(faults, Fees.defaults(), Delays.defaults());
    }

    static SimulationConfig config(FaultInjection faults, Fees fees, Delays delays) {
        return new SimulationConfig(faults, fees, delays);
    }
}
