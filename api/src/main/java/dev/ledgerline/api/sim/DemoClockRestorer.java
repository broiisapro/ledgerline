package dev.ledgerline.api.sim;

import dev.ledgerline.api.processor.ProcessorProperties;
import dev.ledgerline.sim.SimClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;

/**
 * Restores the demo clock when the api starts (decision K45).
 *
 * <p>The milestone every restart has to clear: business time must never move backwards. The clock's
 * offset and the instant it produced at the last advance live in {@code demo_clock}; this bean
 * rebuilds the clock as wall time plus that offset, so it keeps running in real time across the
 * restart, and applies the stored instant as a floor so even a wall clock that jumps backwards
 * cannot restore an earlier time. In embedded mode the simulator engine holds this same clock, so
 * one move covers the ledger, the workers and the processor.
 *
 * <p>In HTTP mode the simulator is a separate service with its own in-memory clock. This bean asks
 * it for the time and advances it to the restored instant only when it is behind, so a simulator
 * that survived the restart is never moved twice. The call happens after all singletons exist but
 * before the context is refreshed, so scheduled workers never see the pre-restore time. A
 * simulator that is down or slow is logged and skipped, never fatal: the rest of the demo does not
 * depend on it being reachable at startup.
 */
public final class DemoClockRestorer implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(DemoClockRestorer.class);

    /** The per-call limit of {@code POST /sim/v1/clock/advance}; longer gaps are sent in chunks. */
    private static final long MAX_ADVANCE_SECONDS = 31_536_000L;

    private final Clock clock;
    private final DemoClockStore store;
    private final ProcessorProperties processor;
    private final SimulatorControlClient simulator;

    DemoClockRestorer(Clock clock, DemoClockStore store, ProcessorProperties processor,
            SimulatorControlClient simulator) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.store = Objects.requireNonNull(store, "store");
        this.processor = Objects.requireNonNull(processor, "processor");
        this.simulator = Objects.requireNonNull(simulator, "simulator");
    }

    @Override
    public void afterSingletonsInstantiated() {
        Instant restored = restoreLocalClock();
        if (processor.mode() == ProcessorProperties.Mode.HTTP) {
            moveSimulator(restored);
        }
    }

    /**
     * Applies the persisted state to the local clock: wall time plus the stored offset, never
     * earlier than the stored instant. The clock's offset is set to the persisted one, not added,
     * so the operation is idempotent. Returns the clock's instant afterwards.
     */
    private Instant restoreLocalClock() {
        Instant wallNow = clock.instant();
        Optional<DemoClockStore.State> persisted = store.restored();
        if (persisted.isEmpty()) {
            return wallNow;
        }
        DemoClockStore.State state = persisted.get();
        Duration desired = state.offset();
        if (wallNow.plus(desired).isBefore(state.simulatedAt())) {
            // the wall clock moved backwards (NTP, a VM resume): the stored instant is the floor
            desired = Duration.between(wallNow, state.simulatedAt());
        }
        if (!(clock instanceof SimClock sim)) {
            throw new IllegalStateException("demo mode did not install the simulated clock");
        }
        Duration delta = desired.minus(sim.offset());
        if (delta.isZero()) {
            return clock.instant();
        }
        sim.advance(delta);
        Instant restored = clock.instant();
        // keep the state truthful for the next restart, including a floor-adjusted restore
        store.save(restored, sim.offset());
        LOG.info("restored the demo clock to {} (persisted instant {}, wall time {})",
                restored, state.simulatedAt(), wallNow);
        return restored;
    }

    /** Moves the simulator forward to {@code target} when its own clock is behind; never backwards. */
    private void moveSimulator(Instant target) {
        try {
            Instant simulatorNow = simulator.clock();
            Duration gap = Duration.between(simulatorNow, target);
            if (gap.isNegative() || gap.isZero()) {
                return;
            }
            // the sim's control takes whole seconds; round up so the processor is never left a
            // fraction of a second behind the restored instant
            long remaining = gap.getSeconds() + (gap.getNano() > 0 ? 1 : 0);
            long moved = 0;
            while (remaining > 0) {
                long chunk = Math.min(remaining, MAX_ADVANCE_SECONDS);
                simulator.advanceClock(chunk);
                remaining -= chunk;
                moved += chunk;
            }
            LOG.info("advanced the simulator clock by {}s to the restored demo instant {}", moved, target);
        } catch (RuntimeException unreachable) {
            // the demo keeps working; the next /sim-control/clock/advance moves the simulator again
            LOG.warn("could not move the simulator clock to the restored demo instant {}; it stays "
                    + "where it is", target, unreachable);
        }
    }
}
