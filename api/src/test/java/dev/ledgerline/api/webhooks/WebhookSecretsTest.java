package dev.ledgerline.api.webhooks;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import org.junit.jupiter.api.Test;

/** The {@code whsec_} secret format of FR-1.20: generation, serialization and decoding. */
class WebhookSecretsTest {

    @Test
    void newSecretIsPrefixedBase64OfThirtyTwoRandomBytes() {
        String secret = WebhookSecrets.newSecret();

        assertTrue(secret.startsWith("whsec_"), secret);
        assertEquals(32, Base64.getDecoder().decode(secret.substring("whsec_".length())).length);
        assertNotEquals(secret, WebhookSecrets.newSecret(), "secrets must not repeat");
    }

    @Test
    void decodeAcceptsThePrefixedAndTheBareForm() {
        byte[] raw = "a 32-byte secret for decoding".getBytes(UTF_8);
        String prefixed = "whsec_" + Base64.getEncoder().encodeToString(raw);

        assertArrayEquals(raw, WebhookSecrets.decode(prefixed));
        assertArrayEquals(raw, WebhookSecrets.decode(prefixed.substring("whsec_".length())));
    }

    @Test
    void encodeAndDecodeRoundTrip() {
        byte[] raw = "another 32-byte secret value!!".getBytes(UTF_8);

        assertArrayEquals(raw, WebhookSecrets.decode(WebhookSecrets.encode(raw)));
    }

    @Test
    void decodeRejectsSomethingThatIsNotBase64() {
        assertThrows(IllegalArgumentException.class, () -> WebhookSecrets.decode("whsec_not base64!"));
    }
}
