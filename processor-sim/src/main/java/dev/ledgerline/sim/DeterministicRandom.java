package dev.ledgerline.sim;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.SplittableRandom;

/**
 * Per-key random streams. Every draw is seeded from the master seed, the caller's idempotency key
 * and a purpose string, so an operation's outcome never depends on how many other calls happened
 * before it and a run can be replayed exactly from its seed.
 */
public final class DeterministicRandom {

    private DeterministicRandom() {
    }

    public static SplittableRandom stream(long seed, String key, String purpose) {
        return new SplittableRandom(seedFor(seed, key, purpose));
    }

    /** The simulated latency of the call with this key: 0 unless a p99 is configured. */
    public static long latencyMillis(FaultInjection faults, String key) {
        if (faults.latencyP99Ms() == 0) {
            return 0;
        }
        double draw = stream(faults.seed(), key, "latency").nextDouble();
        long p50 = faults.latencyP50Ms();
        long p99 = faults.latencyP99Ms();
        if (draw < 0.5) {
            return Math.round(draw / 0.5 * p50);
        }
        if (draw < 0.99) {
            return p50 + Math.round((draw - 0.5) / 0.49 * (p99 - p50));
        }
        return p99 + Math.round((draw - 0.99) / 0.01 * p99);
    }

    private static long seedFor(long seed, String key, String purpose) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 must be available", impossible);
        }
        digest.update(Long.toString(seed).getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(key.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(purpose.getBytes(StandardCharsets.UTF_8));
        byte[] hash = digest.digest();
        long value = 0;
        for (int i = 0; i < Long.BYTES; i++) {
            value = (value << 8) | (hash[i] & 0xffL);
        }
        return value;
    }
}
