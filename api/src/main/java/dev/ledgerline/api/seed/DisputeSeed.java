package dev.ledgerline.api.seed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.SplittableRandom;

/**
 * Picks the processor seed that makes exactly one of the two demo disputes win. The simulator's
 * dispute outcome is {@code new SplittableRandom(SHA-256(seed, key, "dispute")).nextBoolean()}
 * ({@code DeterministicRandom} plus {@code SimulatedProcessorEngine#dispute}), and the demo's
 * payment-intent ids are minted by the API, so the keys only become known after the two intents
 * exist. This class reproduces that one draw and searches the seed space for the pair; the seed is
 * then pinned through {@code PUT /sim-control/faults} before either charge is confirmed. The search
 * is a pure function of the two keys and finds a seed in a handful of tries on average.
 */
final class DisputeSeed {

    private static final int MAX_CANDIDATES = 10_000;

    private DisputeSeed() {
    }

    /** The processor seed that makes {@code winnerKey} win and {@code loserKey} lose. */
    static long find(String winnerKey, String loserKey) {
        for (long candidate = 1; candidate <= MAX_CANDIDATES; candidate++) {
            if (wins(candidate, winnerKey) && !wins(candidate, loserKey)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no processor seed in " + MAX_CANDIDATES
                + " makes one dispute win and the other lose");
    }

    static boolean wins(long seed, String idempotencyKey) {
        return new SplittableRandom(seedFor(seed, idempotencyKey, "dispute")).nextBoolean();
    }

    /** The same derivation as {@code DeterministicRandom.seedFor}. */
    private static long seedFor(long seed, String key, String purpose) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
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
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 must be available", impossible);
        }
    }
}
