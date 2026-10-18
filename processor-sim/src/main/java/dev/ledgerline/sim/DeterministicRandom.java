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
final class DeterministicRandom {

    private DeterministicRandom() {
    }

    static SplittableRandom stream(long seed, String key, String purpose) {
        return new SplittableRandom(seedFor(seed, key, purpose));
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
