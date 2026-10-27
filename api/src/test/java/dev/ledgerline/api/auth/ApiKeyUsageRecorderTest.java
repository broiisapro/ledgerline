package dev.ledgerline.api.auth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.sim.SimClock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Issue #185: the {@code last_used_at} gate writes the first use of each key's minute, keeps the
 * rest of the minute read-only, and can never fail an authenticated request. The clock is the
 * simulator's advanceable one, so "a minute later" is exact rather than a sleep.
 */
class ApiKeyUsageRecorderTest {

    private static final Instant NOON = Instant.parse("2026-10-17T12:00:00Z");

    private final SimClock clock = SimClock.at(NOON);

    @Test
    void theFirstUseOfAKeyWritesImmediately() {
        List<OffsetDateTime> writes = new ArrayList<>();
        ApiKeyUsageRecorder recorder = new ApiKeyUsageRecorder(clock, (keyId, at) -> writes.add(at));

        recorder.recordUse("key_one");

        assertEquals(1, writes.size(), "the first use must record a timestamp");
        assertEquals(NOON, writes.getFirst().toInstant());
    }

    @Test
    void twoUsesWithinAMinuteWriteOnce() {
        AtomicInteger writes = new AtomicInteger();
        ApiKeyUsageRecorder recorder = new ApiKeyUsageRecorder(clock, (keyId, at) -> writes.incrementAndGet());

        recorder.recordUse("key_one");
        clock.advance(Duration.ofSeconds(59));
        recorder.recordUse("key_one");

        assertEquals(1, writes.get(), "the second use is inside the gate's minute");
    }

    @Test
    void aUseAtTheEndOfTheMinuteWritesAgain() {
        AtomicReference<OffsetDateTime> written = new AtomicReference<>();
        AtomicInteger writes = new AtomicInteger();
        ApiKeyUsageRecorder recorder = new ApiKeyUsageRecorder(clock, (keyId, at) -> {
            writes.incrementAndGet();
            written.set(at);
        });

        recorder.recordUse("key_one");
        clock.advance(ApiKeyUsageRecorder.MIN_WRITE_INTERVAL);
        recorder.recordUse("key_one");

        assertEquals(2, writes.get(), "a minute after the write the next use records again");
        assertEquals(NOON.plusSeconds(60), written.get().toInstant());
    }

    @Test
    void eachKeyHasItsOwnGate() {
        AtomicInteger writes = new AtomicInteger();
        ApiKeyUsageRecorder recorder = new ApiKeyUsageRecorder(clock, (keyId, at) -> writes.incrementAndGet());

        recorder.recordUse("key_one");
        recorder.recordUse("key_two");

        assertEquals(2, writes.get(), "one key's write must not suppress another key's");
    }

    @Test
    void concurrentUsesOfOneKeyWriteOnce() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<Thread> writerThread = new AtomicReference<>();
        ApiKeyUsageRecorder recorder = new ApiKeyUsageRecorder(clock, (keyId, at) -> {
            writerThread.set(Thread.currentThread());
            writes.incrementAndGet();
        });

        int callers = 64;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    recorder.recordUse("key_shared");
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, writes.get(), "the compare-and-set must elect exactly one writer for the minute");
        assertTrue(writerThread.get() != null, "one caller must have won the gate");
    }

    @Test
    void aFailedWriteDoesNotEscapeAndStillThrottles() {
        AtomicInteger attempts = new AtomicInteger();
        ApiKeyUsageRecorder recorder = new ApiKeyUsageRecorder(clock, (keyId, at) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("simulated database failure");
        });

        assertDoesNotThrow(() -> recorder.recordUse("key_one"), "a bookkeeping failure must not fail the request");
        clock.advance(Duration.ofSeconds(30));
        assertDoesNotThrow(() -> recorder.recordUse("key_one"));

        assertEquals(1, attempts.get(), "a failed attempt still counts, so it is retried once a minute");
    }
}
