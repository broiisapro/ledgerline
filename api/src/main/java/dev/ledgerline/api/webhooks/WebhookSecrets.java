package dev.ledgerline.api.webhooks;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;

/**
 * Serializes and parses Standard Webhooks symmetric signing secrets (FR-1.20).
 *
 * <p>The spec presents a secret base64-encoded with a {@code whsec_} prefix; the value that signs
 * and verifies is the decoded bytes. {@link #decode} accepts both the prefixed and the bare form
 * (the reference consumer does the same), and {@link #newSecret} draws 32 bytes from
 * {@link SecureRandom}, inside the spec's 24–64 byte range.
 */
public final class WebhookSecrets {

    public static final String PREFIX = "whsec_";

    private static final int SECRET_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private WebhookSecrets() {
    }

    /** A fresh {@code whsec_…} secret carrying 256 bits of entropy. */
    public static String newSecret() {
        byte[] secret = new byte[SECRET_BYTES];
        RANDOM.nextBytes(secret);
        return encode(secret);
    }

    /** The decoded signing key of a serialized secret, with or without the {@code whsec_} prefix. */
    public static byte[] decode(String serialized) {
        Objects.requireNonNull(serialized, "serialized secret");
        String encoded = serialized.startsWith(PREFIX) ? serialized.substring(PREFIX.length()) : serialized;
        return Base64.getDecoder().decode(encoded);
    }

    /** The serialized form of a signing key: {@code whsec_} followed by standard base64. */
    public static String encode(byte[] secret) {
        Objects.requireNonNull(secret, "secret");
        return PREFIX + Base64.getEncoder().encodeToString(secret);
    }
}
