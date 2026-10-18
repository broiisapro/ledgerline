package dev.ledgerline.api.webhooks;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The signer against the Standard Webhooks reference vector and every way a delivery can be
 * tampered with.
 *
 * <p>The vector (secret {@code MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw}, id
 * {@code msg_p5jXN8AQM9LWM0D4loKWxJek}, timestamp {@code 1614265330}, body
 * {@code {"test": 2432232314}} and signature {@code g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=})
 * is the canonical one used by the Standard Webhooks reference implementations and their own test
 * suites, for example
 * https://github.com/standard-webhooks/standard-webhooks/blob/main/libraries/javascript/src/webhook.test.ts
 * ({@code defaultSecret}, {@code defaultMsgID}, {@code defaultPayload}), and it is recomputable as
 * {@code base64(HMAC-SHA256(base64decode(secret), "{id}.{timestamp}.{body}"))}. The same value
 * appears in {@code openapi/ledgerline.yaml} and in the webhook-sink fixtures.
 */
class StandardWebhooksSignerTest {

    // public reference test vector, not a credential
    private static final String REFERENCE_SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"; // gitleaks:allow
    private static final String REFERENCE_ID = "msg_p5jXN8AQM9LWM0D4loKWxJek";
    private static final long REFERENCE_TIMESTAMP = 1614265330L;
    private static final byte[] REFERENCE_BODY = "{\"test\": 2432232314}".getBytes(UTF_8);
    private static final String REFERENCE_SIGNATURE = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=";

    private static final Duration TOLERANCE = Duration.ofMinutes(5);

    @Test
    void signsTheStandardWebhooksReferenceVector() {
        String signature = signerAt(REFERENCE_TIMESTAMP).sign(REFERENCE_ID, REFERENCE_TIMESTAMP,
                REFERENCE_BODY, List.of(WebhookSecrets.decode(REFERENCE_SECRET)));

        assertEquals(REFERENCE_SIGNATURE, signature);
    }

    @Test
    void verifiesTheStandardWebhooksReferenceVector() {
        assertTrue(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                REFERENCE_SIGNATURE, List.of(WebhookSecrets.decode(REFERENCE_SECRET))));
    }

    @Test
    void signsOncePerSecretNewestFirstAndSpaceDelimited() {
        byte[] newest = WebhookSecrets.decode("whsec_AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=");
        byte[] previous = WebhookSecrets.decode("whsec_AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=");

        String header = signerAt(REFERENCE_TIMESTAMP).sign(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                List.of(newest, previous));

        String[] signatures = header.split(" ");
        assertEquals(2, signatures.length);
        assertEquals(signerAt(REFERENCE_TIMESTAMP).sign(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                List.of(newest)), signatures[0]);
        assertTrue(signatures[0].startsWith("v1,"));
        assertTrue(signatures[1].startsWith("v1,"));
    }

    @Test
    void aRotatedHeaderVerifiesAgainstEitherSecret() {
        byte[] newest = WebhookSecrets.decode("whsec_AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=");
        byte[] previous = WebhookSecrets.decode("whsec_AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=");
        String header = signerAt(REFERENCE_TIMESTAMP).sign(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                List.of(newest, previous));

        assertTrue(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                header, List.of(newest)));
        assertTrue(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                header, List.of(previous)));
        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                header, List.of(WebhookSecrets.decode(REFERENCE_SECRET))));
    }

    @Test
    void rejectsATimestampOlderThanTheTolerance() {
        long staleTimestamp = REFERENCE_TIMESTAMP - TOLERANCE.toSeconds() - 1;

        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, staleTimestamp, REFERENCE_BODY,
                signerAt(staleTimestamp).sign(REFERENCE_ID, staleTimestamp, REFERENCE_BODY,
                        List.of(WebhookSecrets.decode(REFERENCE_SECRET))),
                List.of(WebhookSecrets.decode(REFERENCE_SECRET))));
    }

    @Test
    void rejectsATimestampFurtherInTheFutureThanTheTolerance() {
        long futureTimestamp = REFERENCE_TIMESTAMP + TOLERANCE.toSeconds() + 1;

        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, futureTimestamp, REFERENCE_BODY,
                signerAt(futureTimestamp).sign(REFERENCE_ID, futureTimestamp, REFERENCE_BODY,
                        List.of(WebhookSecrets.decode(REFERENCE_SECRET))),
                List.of(WebhookSecrets.decode(REFERENCE_SECRET))));
    }

    @Test
    void acceptsATimestampExactlyAtTheToleranceBoundary() {
        byte[] secret = WebhookSecrets.decode(REFERENCE_SECRET);
        for (long timestamp : List.of(REFERENCE_TIMESTAMP - TOLERANCE.toSeconds(),
                REFERENCE_TIMESTAMP + TOLERANCE.toSeconds())) {
            String header = signerAt(timestamp).sign(REFERENCE_ID, timestamp, REFERENCE_BODY, List.of(secret));

            assertTrue(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, timestamp, REFERENCE_BODY, header,
                    List.of(secret)), "timestamp " + timestamp + " is exactly at the tolerance");
        }
    }

    @Test
    void rejectsATamperedBody() {
        byte[] tampered = "{\"test\": 2432232315}".getBytes(UTF_8);

        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, tampered,
                REFERENCE_SIGNATURE, List.of(WebhookSecrets.decode(REFERENCE_SECRET))));
    }

    @Test
    void rejectsAWrongSecret() {
        byte[] wrong = WebhookSecrets.decode("whsec_AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=");

        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                REFERENCE_SIGNATURE, List.of(wrong)));
    }

    @Test
    void rejectsAnUnknownSchemeAMalformedSignatureOrAMissingHeader() {
        byte[] secret = WebhookSecrets.decode(REFERENCE_SECRET);

        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                "v2,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=", List.of(secret)));
        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                "v1,not base64!", List.of(secret)));
        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                "  ", List.of(secret)));
        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                null, List.of(secret)));
        assertFalse(signerAt(REFERENCE_TIMESTAMP).verify(REFERENCE_ID, REFERENCE_TIMESTAMP, REFERENCE_BODY,
                REFERENCE_SIGNATURE, List.of()));
    }

    @Test
    void verificationComparesSignaturesInConstantTime() {
        JavaClasses classes = new ClassFileImporter().importClasses(StandardWebhooksSigner.class);

        ArchRule rule = ArchRuleDefinition.classes()
                .that().haveFullyQualifiedName(StandardWebhooksSigner.class.getName())
                .should().callMethod(MessageDigest.class, "isEqual", byte[].class, byte[].class)
                .because("FR-1.20: signature comparison must be constant time, never String.equals");
        rule.check(classes);
    }

    private static StandardWebhooksSigner signerAt(long epochSecond) {
        return new StandardWebhooksSigner(
                Clock.fixed(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC),
                new WebhookProperties(TOLERANCE, null, null, null, null));
    }
}
