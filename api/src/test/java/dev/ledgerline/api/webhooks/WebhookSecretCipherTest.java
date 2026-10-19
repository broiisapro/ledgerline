package dev.ledgerline.api.webhooks;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The AES-GCM secret-at-rest format (FR-1.20): round-trip, fresh IVs and tamper rejection. */
class WebhookSecretCipherTest {

    private static final byte[] SECRET = "a decoded signing secret".getBytes(UTF_8);

    private final WebhookSecretCipher cipher = new WebhookSecretCipher(new WebhookProperties(null, null, null, null, null));

    @Test
    void encryptsAndDecryptsTheExactBytes() {
        assertArrayEquals(SECRET, cipher.decrypt(cipher.encrypt(SECRET)));
    }

    @Test
    void everyEncryptionUsesAFreshIv() {
        byte[] first = cipher.encrypt(SECRET);

        assertFalse(java.util.Arrays.equals(first, cipher.encrypt(SECRET)),
                "two encryptions of the same secret must differ");
        assertArrayEquals(SECRET, cipher.decrypt(first));
    }

    @Test
    void aTamperedValueDoesNotDecrypt() {
        byte[] encrypted = cipher.encrypt(SECRET);
        encrypted[encrypted.length - 1] ^= 0x01;

        assertThrows(IllegalStateException.class, () -> cipher.decrypt(encrypted));
    }

    @Test
    void aValueTooShortToCarryAnIvIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> cipher.decrypt(new byte[4]));
        assertThrows(IllegalArgumentException.class, () -> cipher.decrypt(null));
    }

    @Test
    void aKeyOfTheWrongLengthFailsAtStartup() {
        assertThrows(IllegalStateException.class,
                () -> new WebhookSecretCipher(new WebhookProperties(null, "c2hvcnQ=", null, null, null)));
        assertThrows(IllegalStateException.class,
                () -> new WebhookSecretCipher(new WebhookProperties(null, "not base64!", null, null, null)));
    }

    @Test
    void aWrongKeyDoesNotDecryptSomebodyElsesValue() {
        byte[] encrypted = cipher.encrypt(SECRET);
        WebhookSecretCipher other = new WebhookSecretCipher(new WebhookProperties(null,
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", null, null, null));

        assertThrows(IllegalStateException.class, () -> other.decrypt(encrypted));
        assertTrue(encrypted.length > 12, "IV || ciphertext || tag");
    }
}
