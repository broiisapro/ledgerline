package dev.ledgerline.api.webhooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Optional;
import java.util.Random;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/**
 * The FR-1.20 retry schedule: ten attempts, each delay jittered ±20 % from its own base value and
 * divided by the compression factor.
 */
class WebhookScheduleTest {

    @Test
    void theScheduleSpansTenAttemptsFromImmediateToTwentyFourHours() {
        WebhookSchedule schedule = new WebhookSchedule(1.0, new Random(1));

        assertEquals(10, schedule.maxAttempts());
        assertEquals(Duration.ZERO, schedule.delayAfter(0).orElseThrow(),
                "the first attempt is immediate, so it has no delay of its own");
        assertWithin(schedule.delayAfter(1).orElseThrow(), Duration.ofSeconds(5));
        assertWithin(schedule.delayAfter(2).orElseThrow(), Duration.ofMinutes(5));
        assertWithin(schedule.delayAfter(3).orElseThrow(), Duration.ofMinutes(30));
        assertWithin(schedule.delayAfter(4).orElseThrow(), Duration.ofHours(2));
        assertWithin(schedule.delayAfter(5).orElseThrow(), Duration.ofHours(5));
        assertWithin(schedule.delayAfter(6).orElseThrow(), Duration.ofHours(10));
        assertWithin(schedule.delayAfter(7).orElseThrow(), Duration.ofHours(14));
        assertWithin(schedule.delayAfter(8).orElseThrow(), Duration.ofHours(20));
        assertWithin(schedule.delayAfter(9).orElseThrow(), Duration.ofHours(24));
        Optional<Duration> afterTheLastAttempt = schedule.delayAfter(10);
        assertTrue(afterTheLastAttempt.isEmpty(), "the tenth failure is final");
        assertFalse(schedule.delayAfter(-1).isPresent());
    }

    @Test
    void jitterStaysWithinTwentyPercentOfEachBaseDelay() {
        WebhookSchedule schedule = new WebhookSchedule(1.0, new Random(42));

        for (int attempt = 1; attempt < schedule.maxAttempts(); attempt++) {
            assertWithin(schedule.delayAfter(attempt).orElseThrow(), WebhookSchedule.DELAYS.get(attempt));
        }
    }

    @Test
    void jitterIsAppliedToEachDelayNotCumulatively() {
        // this generator draws the maximum every time: +20 % on the first retry, +20 % again on the
        // tenth. If jitter compounded, the tenth delay would be 24 h * 1.2^9 ≈ 124 h, far outside
        // the bound of its own base delay.
        WebhookSchedule schedule = new WebhookSchedule(1.0, new MaxJitter());

        assertWithin(schedule.delayAfter(1).orElseThrow(), Duration.ofSeconds(5));
        assertWithin(schedule.delayAfter(9).orElseThrow(), Duration.ofHours(24));
    }

    @Test
    void compressionDividesTheWholeSchedule() {
        // 0.5 draws no jitter at all, so the delay is exactly the compressed base
        WebhookSchedule schedule = new WebhookSchedule(3600.0, new FixedJitter(0.5));

        assertEquals(Duration.ofSeconds(5).dividedBy(3600), schedule.delayAfter(1).orElseThrow());
        assertEquals(Duration.ofMinutes(30).dividedBy(3600), schedule.delayAfter(3).orElseThrow());
    }

    private static void assertWithin(Duration delay, Duration base) {
        assertTrue(delay.compareTo(base.multipliedBy(79).dividedBy(100)) >= 0,
                delay + " is more than 20 % below " + base);
        assertTrue(delay.compareTo(base.multipliedBy(121).dividedBy(100)) <= 0,
                delay + " is more than 20 % above " + base);
    }

    /** Draws 1.0 every time: the +20 % end of the jitter band. */
    private record MaxJitter() implements RandomGenerator {

        @Override
        public long nextLong() {
            return 1L;
        }

        @Override
        public double nextDouble() {
            return 1.0;
        }
    }

    /** Draws a fixed value in [0, 1): 0.5 is the middle of the jitter band, no jitter at all. */
    private record FixedJitter(double value) implements RandomGenerator {

        @Override
        public long nextLong() {
            return 0L;
        }

        @Override
        public double nextDouble() {
            return value;
        }
    }
}
