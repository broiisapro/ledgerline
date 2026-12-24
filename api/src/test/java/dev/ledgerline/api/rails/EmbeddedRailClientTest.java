package dev.ledgerline.api.rails;

import dev.ledgerline.sim.FaultInjection;
import dev.ledgerline.sim.SimClock;
import dev.ledgerline.sim.rail.RailEngine;
import dev.ledgerline.sim.rail.SimulatedRailEngine;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/** The contract, run against the in-process adapter. */
class EmbeddedRailClientTest extends RailClientContractTest {

    private final SimClock clock = SimClock.at(Instant.parse("2026-10-17T12:00:00Z"));
    private final AtomicReference<FaultInjection> faults = new AtomicReference<>(FaultInjection.clean(SEED));
    private final RailEngine engine = new SimulatedRailEngine(clock, faults::get);
    private final RailClient client = new EmbeddedRailClient(engine);

    @Override
    protected RailClient client() {
        return client;
    }

    @Override
    protected SimulatedPayer payer() {
        return EmbeddedRailClient.payer(engine);
    }

    @Override
    protected RailEngine rail() {
        return engine;
    }

    @Override
    protected void faults(FaultInjection updated) {
        faults.set(updated);
    }

    @Override
    protected Instant now() {
        return clock.instant();
    }

    @Override
    protected void advanceClock(Duration amount) {
        clock.advance(amount);
    }
}
