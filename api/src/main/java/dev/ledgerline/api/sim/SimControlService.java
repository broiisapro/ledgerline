package dev.ledgerline.api.sim;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.processor.EmbeddedProcessorEngine;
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
 * covers both. The post-advance offset and instant are persisted as the restart state (decision
 * K45) and, when a sink URL is configured, the instant is pushed to the reference webhook
 * consumer's verification clock. {@code /sim-control/settlement/run} delegates to
 * {@link SettlementRun}, which adapts Epic 05's reconciliation.
 */
public final class SimControlService {

    private final Clock clock;
    private final ProcessorEngine engine;
    private final SimulatorControlClient simulator;
    private final SettlementRun settlementRun;
    private final DemoClockStore persistence;
    private final WebhookSinkClockClient sink;

    private SimControlService(Clock clock, ProcessorEngine engine, SimulatorControlClient simulator,
            SettlementRun settlementRun, DemoClockStore persistence, WebhookSinkClockClient sink) {
        this.clock = clock;
        this.engine = engine;
        this.simulator = simulator;
        this.settlementRun = settlementRun;
        this.persistence = persistence;
        this.sink = sink;
    }

    /** Embedded mode: faults are read from and written to the in-process engine's accessor bean. */
    static SimControlService embedded(Clock clock, EmbeddedProcessorEngine embedded, SettlementRun settlementRun,
            DemoClockStore persistence, WebhookSinkClockClient sink) {
        return new SimControlService(clock, embedded.engine(), null, settlementRun, persistence, sink);
    }

    /** HTTP mode: faults and clock advances are forwarded to {@code /sim/v1}. */
    static SimControlService viaSimulator(Clock clock, SimulatorControlClient simulator, SettlementRun settlementRun,
            DemoClockStore persistence, WebhookSinkClockClient sink) {
        return new SimControlService(clock, null, simulator, settlementRun, persistence, sink);
    }

    /** The current simulated instant, for the read path; it did not move, so nothing is persisted. */
    public ClockView now() {
        return new ClockView(clock.instant(), null, true);
    }

    /** Advances the api clock (and, in HTTP mode, the simulator's) and answers the new time. */
    public ClockView advance(long durationSeconds) {
        if (simulator != null) {
            simulator.advanceClock(durationSeconds);
        }
        SimClock simClock = simClock();
        simClock.advance(Duration.ofSeconds(durationSeconds));
        Instant now = simClock.instant();
        persistence.save(now, simClock.offset());
        sink.moveTo(now);
        return new ClockView(now, durationSeconds, true);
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

    /**
     * The contract's {@code SimClock}: the current time, how far it moved and that demo mode is on.
     * {@code advancedSeconds} stays null on the read path, where the clock did not move, and is
     * omitted from the JSON (it is optional in the schema). The advance response always carries it.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClockView(Instant now, Long advancedSeconds, boolean demoMode) {
    }
}
