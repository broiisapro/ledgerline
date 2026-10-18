package dev.ledgerline.api.payouts;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * A clock the payouts integration tests move by hand, so an entry's effective instant and an
 * {@code as_of} read (FR-1.7) are asserted without sleeping. Instants are truncated to microseconds
 * because that is the precision PostgreSQL stores.
 */
public final class PayoutTestClock extends Clock {

    private Instant instant;

    public PayoutTestClock(Instant start) {
        this.instant = truncate(start);
    }

    public void advance(Duration by) {
        this.instant = truncate(instant.plus(Objects.requireNonNull(by, "by")));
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

    private static Instant truncate(Instant value) {
        return Objects.requireNonNull(value, "instant").truncatedTo(ChronoUnit.MICROS);
    }
}
