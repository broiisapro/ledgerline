package dev.ledgerline.core;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Objects;

/**
 * Prefixed, time-ordered identifiers (decision K5): {@code <prefix>_} followed by 26 characters of
 * lowercase Crockford base32 over a UUIDv7.
 *
 * <p>The UUIDv7 timestamp comes from the injected {@link Clock} and the random bits from
 * {@link SecureRandom}, so ids sort by creation time, are unguessable, and are reproducible in
 * tests through a fixed or mutable clock. The api module's id generator delegates here, so there is
 * exactly one implementation of the format.
 */
public final class Ids {

    /** Lowercase Crockford base32: digits plus letters without i, l, o and u. */
    private static final char[] CROCKFORD = "0123456789abcdefghjkmnpqrstvwxyz".toCharArray();
    private static final int ID_LENGTH = 26;
    private static final BigInteger MASK_31 = BigInteger.valueOf(31);
    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {
    }

    public static String newId(String prefix, Clock clock) {
        Objects.requireNonNull(prefix, "prefix");
        Objects.requireNonNull(clock, "clock");
        if (prefix.isEmpty() || !prefix.equals(prefix.toLowerCase(java.util.Locale.ROOT))) {
            throw new IllegalArgumentException("id prefix must be non-empty lowercase: " + prefix);
        }
        return prefix + "_" + base32(uuidV7Bytes(clock));
    }

    public static AccountId accountId(Clock clock) {
        return new AccountId(newId("acct", clock));
    }

    public static EntryId entryId(Clock clock) {
        return new EntryId(newId("je", clock));
    }

    /** The 128 bits of a UUIDv7: 48-bit timestamp, version 7, variant 10, 74 random bits. */
    static byte[] uuidV7Bytes(Clock clock) {
        byte[] bytes = new byte[16];
        long millis = clock.millis();
        bytes[0] = (byte) (millis >>> 40);
        bytes[1] = (byte) (millis >>> 32);
        bytes[2] = (byte) (millis >>> 24);
        bytes[3] = (byte) (millis >>> 16);
        bytes[4] = (byte) (millis >>> 8);
        bytes[5] = (byte) millis;
        int randA = RANDOM.nextInt(1 << 12);
        bytes[6] = (byte) (0x70 | (randA >>> 8));
        bytes[7] = (byte) randA;
        bytes[8] = (byte) (0x80 | RANDOM.nextInt(1 << 6));
        byte[] randB = new byte[7];
        RANDOM.nextBytes(randB);
        System.arraycopy(randB, 0, bytes, 9, 7);
        return bytes;
    }

    /** Encodes 128 bits as exactly 26 base32 characters (2 leading zero bits). */
    static String base32(byte[] bytes) {
        BigInteger value = new BigInteger(1, bytes).shiftLeft(2);
        char[] encoded = new char[ID_LENGTH];
        for (int i = 0; i < ID_LENGTH; i++) {
            int shift = 5 * (ID_LENGTH - 1 - i);
            encoded[i] = CROCKFORD[value.shiftRight(shift).and(MASK_31).intValue()];
        }
        return new String(encoded);
    }
}
