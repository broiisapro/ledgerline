package dev.ledgerline.api.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * The shared bucket of one API key, as a value: no database and no clock of its own.
 *
 * <p>Instances take tokens in small leases and spend them from memory. A token that was taken but
 * not spent can still be sent, so it has to count as part of the bucket: if the bucket could refill
 * to a full burst while an instance holds 20 tokens, 220 requests could go out at once. While a
 * lease is held, the bucket therefore fills up only to the burst minus the leased tokens. Since
 * nothing is stored between two leases, {@link #take} works that out afterwards, step by step from
 * the end of one lease to the end of the next.
 *
 * <p>A lease ends when its instance has spent it, or after a while, so an instance that stopped
 * doesn't shrink the bucket forever.
 *
 * @param tokensMicro millionths of a token that nobody has taken
 * @param refilledAt until when arriving tokens have been added
 * @param leases what each instance took last, by instance
 */
record TokenBucket(long tokensMicro, Instant refilledAt, Map<String, Lease> leases) {

    /**
     * Instances' clocks differ a little. A bucket or lease further ahead than this was written before
     * the clock was set back, and waiting for the old time to come round again would block the key.
     */
    private static final Duration CLOCK_TOLERANCE = Duration.ofMinutes(1);

    TokenBucket {
        leases = Map.copyOf(leases);
    }

    static TokenBucket full(RateLimit limit, Instant now) {
        return new TokenBucket(limit.burstMicro(), now, Map.of());
    }

    /**
     * Takes up to {@code limit.leaseSize()} whole tokens for {@code instance}, or none if there are
     * none. The instance must hold nothing any more: {@code releasedAt} is when it spent or gave up
     * the last token of its previous lease, and is ignored if it had none.
     */
    Taken take(String instance, Instant releasedAt, RateLimit limit, Instant now, Duration leaseTime) {
        Instant latestPossibleEnd = now.plus(leaseTime).plus(CLOCK_TOLERANCE);
        Map<String, Lease> stillHeld = new HashMap<>();
        TreeMap<Instant, Long> ended = new TreeMap<>();
        long held = 0;
        for (Map.Entry<String, Lease> entry : leases.entrySet()) {
            Lease lease = entry.getValue();
            boolean own = entry.getKey().equals(instance);
            if (!own && lease.until().isAfter(latestPossibleEnd)) {
                continue;
            }
            Instant end = own ? earlier(earlier(lease.until(), releasedAt), now) : lease.until();
            long tokens = lease.tokens() * RateLimit.MICROS_PER_TOKEN;
            held += tokens;
            if (end.isAfter(now)) {
                stillHeld.put(entry.getKey(), lease);
            } else {
                ended.merge(end, tokens, Long::sum);
            }
        }

        long available = tokensMicro;
        Instant at = refilledAt;
        for (Map.Entry<Instant, Long> end : ended.entrySet()) {
            available = refill(available, at, end.getKey(), limit, held);
            at = later(at, end.getKey());
            held -= end.getValue();
        }
        available = refill(available, at, now, limit, held);

        int granted = (int) Math.min(limit.leaseSize(), available / RateLimit.MICROS_PER_TOKEN);
        if (granted > 0) {
            stillHeld.put(instance, new Lease(granted, now.plus(leaseTime)));
        }
        boolean clockWasSetBack = refilledAt.isAfter(now.plus(CLOCK_TOLERANCE));
        return new Taken(granted, new TokenBucket(available - granted * RateLimit.MICROS_PER_TOKEN,
                clockWasSetBack ? now : later(refilledAt, now), stillHeld), granted > 0 || clockWasSetBack);
    }

    /** Adds what arrives between two instants, up to the burst minus what is held meanwhile. */
    private static long refill(long tokens, Instant from, Instant to, RateLimit limit, long held) {
        long ceiling = Math.max(0, limit.burstMicro() - held);
        return Math.min(ceiling, tokens + limit.arrivedMicro(from, to));
    }

    private static Instant earlier(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Instant later(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    /** {@code tokens} an instance may spend before {@code until}. */
    record Lease(int tokens, Instant until) {
    }

    /**
     * What was granted, and the bucket after it. It only has to be stored if {@code changed}: when
     * nothing was granted, the next take adds up the same time from the bucket that is stored.
     */
    record Taken(int granted, TokenBucket bucket, boolean changed) {
    }
}
