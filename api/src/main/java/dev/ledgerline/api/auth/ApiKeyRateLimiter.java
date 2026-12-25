package dev.ledgerline.api.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Decides whether an API key may send another request.
 *
 * <p>The bucket is shared by all instances, but asking the database about every request would make
 * the limiter the busiest writer of the system. An instance therefore takes up to 20 tokens at once
 * and spends them from memory; {@link TokenBucket} makes sure that instances together still never
 * exceed the limit. Once the bucket is empty, an instance waits until enough has arrived for a full
 * lease, at most {@link #LONGEST_PAUSE}, so a client that keeps sending over its limit doesn't cause
 * a query per request either.
 */
@Component
@EnableConfigurationProperties(RateLimitProperties.class)
class ApiKeyRateLimiter {

    /** How long the bucket counts leased tokens as held. */
    static final Duration LEASE_TIME = Duration.ofSeconds(10);

    /** An instance stops spending this much earlier, so clocks may differ by as much. */
    private static final Duration CLOCK_MARGIN = Duration.ofSeconds(1);

    /** Longest wait for a full lease; with less than one token in this time, the wait is for that token. */
    private static final Duration LONGEST_PAUSE = Duration.ofMillis(200);

    /** Keys tracked before unused ones are dropped, as in {@link ApiKeyUsageRecorder}. */
    private static final int PRUNE_THRESHOLD = 1_024;

    private final RateLimitBuckets buckets;
    private final Clock clock;
    private final RateLimit defaultLimit;
    private final String instance = UUID.randomUUID().toString();
    private final ConcurrentHashMap<String, Tokens> held = new ConcurrentHashMap<>();

    @Autowired
    ApiKeyRateLimiter(RateLimitBuckets buckets, Clock clock, RateLimitProperties properties) {
        this(buckets, clock, properties.limit());
    }

    ApiKeyRateLimiter(RateLimitBuckets buckets, Clock clock, RateLimit defaultLimit) {
        this.buckets = buckets;
        this.clock = clock;
        this.defaultLimit = defaultLimit;
    }

    /** Counts one request; {@code ownPerSecond} is the key's own limit, or null for the default. */
    Decision check(String keyId, Integer ownPerSecond) {
        RateLimit limit = ownPerSecond == null ? defaultLimit : defaultLimit.withRate(ownPerSecond);
        prune();
        while (true) {
            Decision decision = held.computeIfAbsent(keyId, Tokens::new).spend(limit);
            if (decision != null) {
                return decision;
            }
        }
    }

    private void prune() {
        if (held.size() > PRUNE_THRESHOLD) {
            Instant unusedSince = now().minus(LEASE_TIME);
            held.values().removeIf(tokens -> tokens.retireIfUnusedSince(unusedSince));
        }
    }

    /** At the database's precision, so that a stored instant reads back the same. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * @param remaining requests that can be sent right now
     * @param resetSeconds until the full burst is available again
     * @param retryAfterSeconds 0 if allowed
     */
    record Decision(boolean allowed, RateLimit limit, long remaining, long resetSeconds, long retryAfterSeconds) {
    }

    /** This instance's tokens of one key. Requests of the same key take turns; other keys don't wait. */
    private final class Tokens {

        private final String keyId;
        private RateLimit limit;
        private int count;
        private Instant usableUntil;
        /** When the last token was spent or given up. */
        private Instant releasedAt;
        /** What was left in the bucket at {@link #leasedAt}. */
        private long leftMicro;
        private Instant leasedAt;
        private Instant pausedUntil;
        private boolean retired;

        private Tokens(String keyId) {
            this.keyId = keyId;
        }

        /** Null if this object was dropped from the map in the meantime: a second one may exist by now. */
        private synchronized Decision spend(RateLimit current) {
            if (retired) {
                return null;
            }
            Instant now = now();
            if (releasedAt == null) {
                releasedAt = now;
            }
            if (!current.equals(limit)) {
                limit = current;
                giveUp(now);
                pausedUntil = null;
            }
            if (count > 0 && !now.isBefore(usableUntil)) {
                giveUp(usableUntil);
            }
            if (count == 0 && !paused(now)) {
                lease(now);
            }
            if (count == 0) {
                return new Decision(false, limit, 0, resetSeconds(now), Math.max(1, seconds(now, pausedUntil)));
            }
            count--;
            releasedAt = now;
            return new Decision(true, limit, remaining(now), resetSeconds(now), 0);
        }

        private synchronized boolean retireIfUnusedSince(Instant instant) {
            retired = releasedAt != null && releasedAt.isBefore(instant);
            return retired;
        }

        private void giveUp(Instant at) {
            if (count > 0) {
                count = 0;
                releasedAt = at;
            }
        }

        private void lease(Instant now) {
            TokenBucket.Taken taken = buckets.take(keyId, instance, releasedAt, limit, now, LEASE_TIME);
            count = taken.granted();
            usableUntil = now.plus(LEASE_TIME).minus(CLOCK_MARGIN);
            leftMicro = taken.bucket().tokensMicro();
            leasedAt = now;
            pausedUntil = leftMicro >= RateLimit.MICROS_PER_TOKEN ? null : now.plus(pause());
        }

        private Duration pause() {
            Duration oneToken = limit.timeFor(RateLimit.MICROS_PER_TOKEN - leftMicro);
            Duration fullLease = limit.timeFor(limit.leaseSize() * RateLimit.MICROS_PER_TOKEN - leftMicro);
            Duration worthwhile = fullLease.compareTo(LONGEST_PAUSE) < 0 ? fullLease : LONGEST_PAUSE;
            return worthwhile.compareTo(oneToken) < 0 ? oneToken : worthwhile;
        }

        /** A pause that seems longer than any pause was set before the clock was set back. */
        private boolean paused(Instant now) {
            return pausedUntil != null && now.isBefore(pausedUntil)
                    && !pausedUntil.isAfter(now.plus(pause()));
        }

        private long remaining(Instant now) {
            return count + (paused(now) ? 0 : bucketMicro(now) / RateLimit.MICROS_PER_TOKEN);
        }

        private long resetSeconds(Instant now) {
            long missing = limit.burstMicro() - count * RateLimit.MICROS_PER_TOKEN - bucketMicro(now);
            return ceilSeconds(limit.timeFor(missing));
        }

        /** What the bucket holds by now if no other instance has taken from it. */
        private long bucketMicro(Instant now) {
            return Math.min(limit.burstMicro() - count * RateLimit.MICROS_PER_TOKEN,
                    leftMicro + limit.arrivedMicro(leasedAt, now));
        }

        private static long seconds(Instant from, Instant to) {
            return ceilSeconds(Duration.between(from, to));
        }

        private static long ceilSeconds(Duration duration) {
            return Math.ceilDiv(duration.toMillis() + (duration.toNanosPart() % 1_000_000 == 0 ? 0 : 1), 1_000L);
        }
    }
}
