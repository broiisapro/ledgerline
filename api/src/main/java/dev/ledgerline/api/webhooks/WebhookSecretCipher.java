package dev.ledgerline.api.webhooks;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Encrypts endpoint signing secrets at rest (FR-1.20: the {@code whsec_} secret is returned once
 * and never readable again, so it is stored encrypted rather than hashed — the dispatcher has to
 * recover the exact bytes to sign).
 *
 * <p>AES-GCM with a random 96-bit IV per encryption; the stored value is {@code IV || ciphertext ||
 * tag}, so no separate IV column is needed. The key is {@code ledgerline.webhooks.secrets-key},
 * base64 of 32 bytes (AES-256), fed from {@code LEDGERLINE_SECRETS_KEY} outside local development.
 */
@Component
public class WebhookSecretCipher {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String ALGORITHM = "AES";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public WebhookSecretCipher(WebhookProperties properties) {
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(properties.secretsKey());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("ledgerline.webhooks.secrets-key must be base64", invalid);
        }
        if (keyBytes.length != KEY_BYTES) {
            throw new IllegalStateException("ledgerline.webhooks.secrets-key must decode to " + KEY_BYTES
                    + " bytes (AES-256), got " + keyBytes.length);
        }
        this.key = new SecretKeySpec(keyBytes, ALGORITHM);
    }

    /** {@code IV || ciphertext || tag}. */
    public byte[] encrypt(byte[] plaintext) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext);
            return ByteBuffer.allocate(iv.length + ciphertext.length).put(iv).put(ciphertext).array();
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("AES/GCM is required by every JRE", impossible);
        }
    }

    public byte[] decrypt(byte[] stored) {
        if (stored == null || stored.length <= IV_BYTES) {
            throw new IllegalArgumentException("an encrypted webhook secret is IV || ciphertext || tag");
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, 0, IV_BYTES));
            return cipher.doFinal(stored, IV_BYTES, stored.length - IV_BYTES);
        } catch (GeneralSecurityException tamperedOrWrongKey) {
            throw new IllegalStateException("the stored webhook secret could not be decrypted", tamperedOrWrongKey);
        }
    }
}
