package dev.ledgerline.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.sim.SimClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** One or more instances with a shared bucket in memory, on a clock the test moves. */
class ApiKeyRateLimiterTest {

    private static final RateLimit LIMIT = new RateLimit(100, 200);
    private static final String KEY = "key_1";

    private final SimClock clock = SimClock.at(Instant.parse("2027-01-04T12:00:00Z"));
    private final Buckets buckets = new Buckets();
    private final ApiKeyRateLimiter limiter = new ApiKeyRateLimiter(buckets, clock, LIMIT);

    @Test
    void aBurstIsRefusedAfterTwoHundredRequests() {
        for (int i = 1; i <= 200; i++) {
            ApiKeyRateLimiter.Decision decision = limiter.check(KEY, null);
            assertTrue(decision.allowed(), "request " + i);
            assertEquals(200 - i, decision.remaining(), "request " + i);
        }

        ApiKeyRateLimiter.Decision refused = limiter.check(KEY, null);
        assertEquals(new ApiKeyRateLimiter.Decision(false, LIMIT, 0, 2, 1), refused);
        assertEquals(200, allowed(limiter, "key_2", null, 300), "another key has its own bucket");
    }

    @Test
    void theHeadersCountDownToAFullBurst() {
        assertEquals(1, limiter.check(KEY, null).resetSeconds(), "one token is back in 10 ms, rounded up");
        allowed(limiter, KEY, null, 150);
        assertEquals(2, limiter.check(KEY, null).resetSeconds());

        clock.advance(Duration.ofSeconds(10));
        ApiKeyRateLimiter.Decision later = limiter.check(KEY, null);
        assertEquals(199, later.remaining());
        assertEquals(1, later.resetSeconds());
    }

    @Test
    void aClientOverItsLimitGetsTheAverageRateAndCausesFewWrites() {
        allowed(limiter, KEY, null, 200);
        int before = buckets.takes;

        int allowed = 0;
        for (int i = 0; i < 10_000; i++) {
            clock.advance(Duration.ofMillis(1));
            allowed += limiter.check(KEY, null).allowed() ? 1 : 0;
        }

        assertEquals(1_000, allowed, 20, "10 seconds at 100 a second");
        assertTrue(buckets.takes - before <= allowed / 20 + 2, (buckets.takes - before) + " takes for " + allowed);
    }

    @Test
    void aThousandRequestsNeedAtMostOneTakePerTwenty() {
        assertEquals(1_000, allowed(limiter, KEY, 10_000, 1_000));
        assertEquals(50, buckets.takes);
    }

    @Test
    void aClientWithinItsLimitIsNeverRefused() {
        for (int i = 0; i < 5_000; i++) {
            clock.advance(Duration.ofMillis(11));
            assertTrue(limiter.check(KEY, null).allowed(), "request " + i + " at 91 a second");
        }
    }

    @Test
    void aSlowKeyIsToldWhenItsNextTokenArrives() {
        assertEquals(2, allowed(limiter, KEY, 1, 5));
        assertEquals(1, limiter.check(KEY, 1).retryAfterSeconds());

        clock.advance(Duration.ofMillis(999));
        assertFalse(limiter.check(KEY, 1).allowed());
        clock.advance(Duration.ofMillis(1));
        assertTrue(limiter.check(KEY, 1).allowed());
    }

    @Test
    void aNewLimitAppliesToTheNextRequest() {
        assertEquals(200, allowed(limiter, KEY, null, 300));

        clock.advance(Duration.ofMillis(10));
        assertEquals(100, allowed(limiter, KEY, 10_000, 300), "10 ms at 10,000 a second");
        clock.advance(Duration.ofHours(1));
        assertEquals(10, allowed(limiter, KEY, 5, 300));
    }

    @Test
    void theKeyWorksAgainAfterTheClockWasSetBack() {
        clock.advance(Duration.ofDays(30));
        allowed(limiter, KEY, null, 300);

        clock.advance(Duration.ofDays(-30));
        assertFalse(limiter.check(KEY, null).allowed());
        clock.advance(Duration.ofMillis(200));
        assertEquals(20, allowed(limiter, KEY, null, 300));
    }

    @Test
    void threadsAndInstancesTogetherGetOneBurst() throws Exception {
        List<ApiKeyRateLimiter> instances = List.of(limiter, new ApiKeyRateLimiter(buckets, clock, LIMIT),
                new ApiKeyRateLimiter(buckets, clock, LIMIT));
        int allowed = 0;
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                ApiKeyRateLimiter instance = instances.get(i % 3);
                results.add(threads.submit(() -> allowed(instance, KEY, null, 50)));
            }
            for (Future<Integer> result : results) {
                allowed += result.get();
            }
        }
        assertEquals(200, allowed);
    }

    @Test
    void unusedKeysAreForgottenWithoutGivingTokensAway() {
        assertEquals(200, allowed(limiter, KEY, null, 300));
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 3_000; i++) {
            limiter.check("other_" + i, null);
        }
        assertEquals(100, allowed(limiter, KEY, null, 300), "one second at 100 a second");

        clock.advance(Duration.ofSeconds(11));
        assertEquals(200, allowed(limiter, KEY, null, 300));
    }

    private static int allowed(ApiKeyRateLimiter limiter, String key, Integer ownPerSecond, int requests) {
        int allowed = 0;
        for (int i = 0; i < requests; i++) {
            allowed += limiter.check(key, ownPerSecond).allowed() ? 1 : 0;
        }
        return allowed;
    }

    /** What the database does: one bucket per key, one instance at a time. */
    private static final class Buckets implements RateLimitBuckets {

        private final Map<String, TokenBucket> stored = new HashMap<>();
        private int takes;

        @Override
        public synchronized TokenBucket.Taken take(String keyId, String instance, Instant releasedAt, RateLimit limit,
                Instant now, Duration leaseTime) {
            takes++;
            TokenBucket.Taken taken = stored.computeIfAbsent(keyId, id -> TokenBucket.full(limit, now))
                    .take(instance, releasedAt, limit, now, leaseTime);
            if (taken.changed()) {
                stored.put(keyId, taken.bucket());
            }
            return taken;
        }
    }
}
