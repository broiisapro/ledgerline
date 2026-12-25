package dev.ledgerline.api.auth;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * How much an API key may send: {@code perSecond} requests on average, and at most {@code burst}
 * at once. Amounts of tokens are counted in millionths, because at {@code n} requests a second
 * exactly {@code n} millionths arrive each microsecond, so no rounding can add up.
 */
record RateLimit(int perSecond, int burst) {

    static final long MICROS_PER_TOKEN = 1_000_000;

    /** The most tokens an instance takes from the shared bucket at once. */
    private static final int MAX_LEASE = 20;

    RateLimit {
        if (perSecond < 1 || burst < 1) {
            throw new IllegalArgumentException("a rate limit needs at least 1 request a second and a burst of 1: "
                    + perSecond + ", " + burst);
        }
    }

    /** This limit for a key with its own rate; its bursts grow or shrink in proportion. */
    RateLimit withRate(int ownPerSecond) {
        long ownBurst = Math.ceilDiv((long) burst * ownPerSecond, perSecond);
        return new RateLimit(ownPerSecond, Math.toIntExact(Math.min(ownBurst, Integer.MAX_VALUE)));
    }

    /**
     * The tokens to take at once. Small limits are taken in small steps, so that an instance which
     * goes quiet never sits on more than a tenth of a burst.
     */
    int leaseSize() {
        return Math.clamp(burst / 10, 1, MAX_LEASE);
    }

    long burstMicro() {
        return burst * MICROS_PER_TOKEN;
    }

    /** What arrives between two instants, but no more than a full burst; nothing if time ran backwards. */
    long arrivedMicro(Instant from, Instant to) {
        if (!to.isAfter(from)) {
            return 0;
        }
        // capping the time also keeps the product from overflowing
        long micros = Math.min(ChronoUnit.MICROS.between(from, to), Math.ceilDiv(burstMicro(), perSecond));
        return Math.min(burstMicro(), micros * perSecond);
    }

    /** How long it takes until {@code missingMicro} more has arrived. */
    Duration timeFor(long missingMicro) {
        return Duration.of(Math.ceilDiv(Math.max(0, missingMicro), perSecond), ChronoUnit.MICROS);
    }
}
