package dev.ledgerline.api;

import java.time.Instant;

/**
 * The instant a PostgreSQL {@code timestamptz} actually stores. The column keeps microseconds, so
 * an in-memory {@link Instant} with a nanosecond tail is rounded on the way in — half to even, as
 * {@code rint} rounds, not away from zero:
 *
 * <pre>
 * '2026-10-27T00:00:00.123456789Z'::timestamptz  ->  .123457
 * '2026-10-27T00:00:00.123456500Z'::timestamptz  ->  .123456   (tie to even)
 * '2026-10-27T00:00:00.999999500Z'::timestamptz  ->  +1 s
 * </pre>
 *
 * <p>macOS {@code Instant.now()} happens to have microsecond resolution, Linux has nanoseconds, so
 * an assertion that compares a clock instant with a row read back is green on one OS and red on the
 * other unless it compares like for like (decision K56). Test-only helper: production code always
 * writes microsecond-precision instants from its injected clock.
 */
public final class DatabaseInstants {

    private static final long NANOS_PER_MICRO = 1_000L;
    private static final long MICROS_PER_SECOND = 1_000_000L;

    private DatabaseInstants() {
    }

    /** The value PostgreSQL stores for {@code instant}: rounded to microseconds, ties to even. */
    public static Instant roundToMicros(Instant instant) {
        long seconds = instant.getEpochSecond();
        long micros = instant.getNano() / NANOS_PER_MICRO;
        long remainder = instant.getNano() % NANOS_PER_MICRO;
        if (remainder > NANOS_PER_MICRO / 2
                || (remainder == NANOS_PER_MICRO / 2 && (micros & 1L) == 1L)) {
            micros++;
        }
        if (micros == MICROS_PER_SECOND) {
            seconds++;
            micros = 0;
        }
        return Instant.ofEpochSecond(seconds, micros * NANOS_PER_MICRO);
    }
}
