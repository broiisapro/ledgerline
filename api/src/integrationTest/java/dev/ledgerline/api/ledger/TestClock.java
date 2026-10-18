package dev.ledgerline.api.ledger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * A clock the ledger integration tests move by hand: FR-1.7's monotonicity and the hold expiry of
 * FR-1.5 are asserted by setting the clock, never by sleeping. Instants are truncated to
 * microseconds because that is the precision PostgreSQL stores.
 */
final class TestClock extends Clock {

    static TestClock at(Instant start) {
        return new TestClock(truncate(start));
    }

    private Instant instant;

    private TestClock(Instant instant) {
        this.instant = instant;
    }

    void set(Instant newInstant) {
        this.instant = truncate(newInstant);
    }

    void advance(Duration duration) {
        set(instant.plus(Objects.requireNonNull(duration, "duration")));
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return Clock.fixed(instant, zone);
    }

    @Override
    public Instant instant() {
        return instant;
    }

    private static Instant truncate(Instant instant) {
        return Objects.requireNonNull(instant, "instant").truncatedTo(ChronoUnit.MICROS);
    }
}
