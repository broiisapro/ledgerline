package dev.ledgerline.sim;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A clock that follows a real base clock plus an accumulated offset, so the simulator can keep
 * running in real time and still have its time moved forward instantly (the demo's {@code
 * POST /sim/v1/clock/advance} control). All business logic reads the injected clock; nothing in the
 * simulator calls the system clock directly.
 *
 * <p>The zone is always UTC: business dates in the simulator and the ledger are UTC dates
 * (PRD section 5).
 */
public final class SimClock extends Clock {

    private final Clock base;
    private final AtomicReference<Duration> offset;

    public SimClock(Clock base) {
        this(base, Duration.ZERO);
    }

    public SimClock(Clock base, Duration offset) {
        this.base = Objects.requireNonNull(base, "base");
        this.offset = new AtomicReference<>(Objects.requireNonNull(offset, "offset"));
    }

    /** A clock frozen at the given instant, advanceable in tests. */
    public static SimClock at(Instant start) {
        return new SimClock(Clock.fixed(start, ZoneOffset.UTC));
    }

    /** Moves this clock forward (or backward, for tests) by {@code amount}. */
    public void advance(Duration amount) {
        Objects.requireNonNull(amount, "amount");
        offset.updateAndGet(current -> current.plus(amount));
    }

    /** The accumulated offset against the base clock. */
    public Duration offset() {
        return offset.get();
    }

    @Override
    public Instant instant() {
        return base.instant().plus(offset.get());
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }
}
