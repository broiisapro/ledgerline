package dev.ledgerline.api.idempotency;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test double that lets the idempotency ITs control the effect endpoint: hold the handler open so
 * concurrent requests really overlap, inject a failure after the effect, and observe how many
 * handlers ever run at once (a correctly claimed key runs exactly one).
 */
public class TestEffectProbe {

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();

    private volatile boolean failAfterEffect;
    private volatile CountDownLatch release = new CountDownLatch(0);
    private volatile long holdMillis;
    private final AtomicInteger conflictsToInject = new AtomicInteger();

    void enter() {
        int now = inFlight.incrementAndGet();
        maxInFlight.accumulateAndGet(now, Math::max);
    }

    void exit() {
        inFlight.decrementAndGet();
    }

    void holdFor(long millis) {
        this.holdMillis = millis;
    }

    void injectConflicts(int count) {
        conflictsToInject.set(count);
    }

    boolean consumeConflict() {
        return conflictsToInject.getAndUpdate(value -> value > 0 ? value - 1 : 0) > 0;
    }

    void releaseWhen(CountDownLatch gate) {
        this.release = gate;
    }

    void failAfterEffect(boolean fail) {
        this.failAfterEffect = fail;
    }

    boolean failAfterEffect() {
        return failAfterEffect;
    }

    void awaitRelease() throws InterruptedException {
        release.await(5, TimeUnit.SECONDS);
        if (holdMillis > 0) {
            Thread.sleep(holdMillis);
        }
    }

    int maxInFlight() {
        return maxInFlight.get();
    }

    void reset() {
        inFlight.set(0);
        maxInFlight.set(0);
        failAfterEffect = false;
        release = new CountDownLatch(0);
        holdMillis = 0;
        conflictsToInject.set(0);
    }
}
