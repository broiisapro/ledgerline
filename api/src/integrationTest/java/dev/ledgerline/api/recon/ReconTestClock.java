package dev.ledgerline.api.recon;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * The clock the reconciliation integration tests move by hand: business dates, the settlement
 * file's {@code occurred_at} timestamps and the future-date validation are all asserted by setting
 * the clock, never by waiting. Instants are truncated to microseconds because that is the precision
 * PostgreSQL stores.
 */
public final class ReconTestClock extends Clock {

    public static ReconTestClock at(Instant start) {
        return new ReconTestClock(truncate(start));
    }

    private Instant instant;

    private ReconTestClock(Instant instant) {
        this.instant = instant;
    }

    public void set(Instant newInstant) {
        this.instant = truncate(newInstant);
    }

    public void advance(Duration duration) {
        set(instant.plus(Objects.requireNonNull(duration, "duration")));
    }

    public Instant now() {
        return instant;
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
