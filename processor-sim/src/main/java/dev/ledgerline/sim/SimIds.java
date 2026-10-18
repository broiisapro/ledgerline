package dev.ledgerline.sim;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Deterministic identifiers for the simulator: {@code <prefix>_} followed by 26 characters of
 * lowercase Crockford base32 derived from SHA-256 over the master seed and the inputs.
 *
 * <p>The same seed and inputs produce the same id on every run and in every process, which is what
 * makes events, processor references and settlement files stable across restarts (FR-1.16, FR-1.23).
 * These ids are the simulator's own; the ledger's ids come from {@code dev.ledgerline.core.Ids}.
 */
public final class SimIds {

    private static final char[] CROCKFORD = "0123456789abcdefghjkmnpqrstvwxyz".toCharArray();
    private static final int LENGTH = 26;
    private static final int BITS_PER_CHAR = 5;

    private SimIds() {
    }

    /**
     * Derives an id from the master seed and the given parts (typically the idempotency key and the
     * object kind). Parts are length-prefixed so that {@code ("ab", "c")} and {@code ("a", "bc")}
     * cannot collide.
     */
    public static String derive(String prefix, long seed, String... parts) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 must be available", impossible);
        }
        digest.update(Long.toString(seed).getBytes(StandardCharsets.UTF_8));
        digest.update((byte) ':');
        digest.update(prefix.getBytes(StandardCharsets.UTF_8));
        for (String part : parts) {
            byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
            digest.update((byte) ':');
            digest.update((byte) (bytes.length >>> 8));
            digest.update((byte) bytes.length);
            digest.update(bytes);
        }
        return prefix + "_" + encode(digest.digest());
    }

    static String encode(byte[] digest) {
        StringBuilder encoded = new StringBuilder(LENGTH);
        int bitIndex = 0;
        for (int position = 0; position < LENGTH; position++) {
            int value = 0;
            for (int bit = 0; bit < BITS_PER_CHAR; bit++) {
                int byteIndex = bitIndex >>> 3;
                int offset = 7 - (bitIndex & 7);
                value = (value << 1) | ((digest[byteIndex] >>> offset) & 1);
                bitIndex++;
            }
            encoded.append(CROCKFORD[value]);
        }
        return encoded.toString();
    }
}
