package dev.ledgerline.api.sim;

import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.sim.ProcessorEngine;
import dev.ledgerline.sim.SimClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

/**
 * The demo console's behaviour (FR-1.29), independent of how the simulator is reached.
 *
 * <p>{@link #advance(long)} always moves the api's own clock — the {@link SimClock} that
 * {@code TimeConfig} installs in demo mode and that workers and schedulers read — and, in HTTP
 * mode, forwards the same advance to the simulator service first so the processor's clock moves
 * with it. In embedded mode the processor engine was built with the api's clock bean, so one move
 * covers both. {@code /sim-control/settlement/run} delegates to {@link SettlementRun}, which
 * answers {@code 501 not_implemented} until reconciliation (Epic 05) lands.
 */
public final class SimControlService {

    private final Clock clock;
    private final ProcessorEngine engine;
    private final SimulatorControlClient simulator;
    private final SettlementRun settlementRun;

    private SimControlService(Clock clock, ProcessorEngine engine, SimulatorControlClient simulator,
            SettlementRun settlementRun) {
        this.clock = clock;
        this.engine = engine;
        this.simulator = simulator;
        this.settlementRun = settlementRun;
    }

    /** Embedded mode: faults are read from and written to the in-process engine. */
    static SimControlService embedded(Clock clock, ProcessorClient client, SettlementRun settlementRun) {
        return new SimControlService(clock, EmbeddedEngineAccess.engine(client), null, settlementRun);
    }

    /** HTTP mode: faults and clock advances are forwarded to {@code /sim/v1}. */
    static SimControlService viaSimulator(Clock clock, SimulatorControlClient simulator, SettlementRun settlementRun) {
        return new SimControlService(clock, null, simulator, settlementRun);
    }

    /** Advances the api clock (and, in HTTP mode, the simulator's) and answers the new time. */
    public ClockView advance(long durationSeconds) {
        if (simulator != null) {
            simulator.advanceClock(durationSeconds);
        }
        simClock().advance(Duration.ofSeconds(durationSeconds));
        return new ClockView(clock.instant(), durationSeconds, true);
    }

    public SimFaults faults() {
        return simulator != null ? simulator.faults() : SimFaults.from(engine.faults());
    }

    public SimFaults updateFaults(SimFaults requested) {
        var updated = requested.toFaultInjection();
        if (simulator != null) {
            return simulator.updateFaults(SimFaults.from(updated));
        }
        engine.updateFaults(updated);
        return SimFaults.from(engine.faults());
    }

    public SettlementRun.Result runSettlement(LocalDate settlementDateUtc) {
        return settlementRun.run(settlementDateUtc);
    }

    private SimClock simClock() {
        if (clock instanceof SimClock sim) {
            return sim;
        }
        throw new IllegalStateException("demo mode did not install the simulated clock");
    }

    /** The contract's {@code SimClock}: the new time, how far it moved and that demo mode is on. */
    public record ClockView(Instant now, long advancedSeconds, boolean demoMode) {
    }
}
