package dev.ledgerline.api.webhooks;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Produces the Java-signed fixtures {@code tools/webhook-sink} verifies: deliveries signed by
 * {@link StandardWebhooksSigner} are written in the sink's existing fixture format, and
 * {@code verify.test.ts} picks them up unchanged, so interoperability with the official
 * {@code standardwebhooks} library is cross-verified rather than asserted (FR-1.20).
 *
 * <p>Regenerate with anything the signer changed:
 * <pre>
 * LEDGERLINE_WEBHOOK_FIXTURES_WRITE=true ./gradlew --no-daemon :api:test \
 *     --tests dev.ledgerline.api.webhooks.JavaSignedFixtureGenerator
 * </pre>
 * Without the variable the test is the drift check: the committed files must be byte-identical to
 * what the signer produces right now.
 */
class JavaSignedFixtureGenerator {

    /** Set this (or the equivalent system property) to rewrite the fixture files. */
    private static final String WRITE = "LEDGERLINE_WEBHOOK_FIXTURES_WRITE";

    // synthetic fixture secrets, not credentials
    private static final String CURRENT_SECRET = "whsec_evqxI/V3PZabm3SN3jqM1BB9KQeJnawIIiD1RakutIU="; // gitleaks:allow
    private static final String PREVIOUS_SECRET = "whsec_lcNcju6ih8hQNY7Ue/PXEnpUM7cSCJqXe1QpGKf2Pq4="; // gitleaks:allow
    private static final String OTHER_SECRET = "whsec_wINcHmWlXK5hUIcHsesNpPNVkbzUPjLjQlWMHI8cx4I="; // gitleaks:allow

    private static final String EVENT_ID = "evt_4wx8983kvvv31p3bjxq7zg9bgm";
    private static final long TIMESTAMP = 1_792_400_000L;
    private static final String BODY = "{\"id\":\"evt_4wx8983kvvv31p3bjxq7zg9bgm\","
            + "\"type\":\"payment_intent.succeeded\",\"api_version\":\"2027-02-01\","
            + "\"created\":\"2026-10-17T14:03:25Z\",\"data\":{\"object\":"
            + "{\"id\":\"pi_12cn5n7129d5cck25fqxdzjrzw\","
            + "\"merchant_id\":\"mch_v6ptrh4c51w9y14ybax0hxdgzg\",\"amount_minor\":10000,"
            + "\"currency\":\"CAD\",\"state\":\"succeeded\",\"refunds\":{\"total_minor\":0,\"count\":0},"
            + "\"metadata\":{},\"created_at\":\"2026-10-17T14:03:21Z\","
            + "\"updated_at\":\"2026-10-17T14:03:24Z\"}}}";
    private static final String TAMPERED_BODY = BODY.replace("\"amount_minor\":10000", "\"amount_minor\":10001");

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Test
    void theJavaSignedFixturesMatchWhatTheSignerProduces() throws IOException {
        Map<String, String> fixtures = generate();
        Path directory = fixturesDirectory();
        boolean write = Boolean.getBoolean("ledgerline.webhook.fixtures.write")
                || "true".equalsIgnoreCase(System.getenv(WRITE));
        if (write) {
            Files.createDirectories(directory);
            for (Map.Entry<String, String> fixture : fixtures.entrySet()) {
                Files.writeString(directory.resolve(fixture.getKey()), fixture.getValue(), UTF_8);
            }
        }
        for (Map.Entry<String, String> fixture : fixtures.entrySet()) {
            Path file = directory.resolve(fixture.getKey());
            assertTrue(Files.exists(file), () -> "missing " + file + "; rerun with " + WRITE + "=true");
            assertEquals(fixture.getValue(), Files.readString(file, UTF_8),
                    () -> "stale " + file + "; rerun with " + WRITE + "=true");
        }
    }

    private static Map<String, String> generate() {
        StandardWebhooksSigner signer = new StandardWebhooksSigner(
                Clock.fixed(Instant.ofEpochSecond(TIMESTAMP), ZoneOffset.UTC),
                new WebhookProperties(Duration.ofMinutes(5), null, null, null, null));
        byte[] current = WebhookSecrets.decode(CURRENT_SECRET);
        byte[] previous = WebhookSecrets.decode(PREVIOUS_SECRET);

        Map<String, String> fixtures = new LinkedHashMap<>();
        fixtures.put("java-signed-payment-intent-succeeded.json", fixture(
                CURRENT_SECRET, EVENT_ID, TIMESTAMP, BODY, signer.sign(EVENT_ID, TIMESTAMP, bytes(BODY),
                        List.of(current)), true));
        fixtures.put("java-signed-rotated-secret.json", fixture(
                PREVIOUS_SECRET, EVENT_ID, TIMESTAMP, BODY, signer.sign(EVENT_ID, TIMESTAMP, bytes(BODY),
                        List.of(current, previous)), true));
        fixtures.put("java-signed-wrong-secret.json", fixture(
                OTHER_SECRET, EVENT_ID, TIMESTAMP, BODY, signer.sign(EVENT_ID, TIMESTAMP, bytes(BODY),
                        List.of(current)), false));
        fixtures.put("java-signed-tampered-body.json", fixture(
                CURRENT_SECRET, EVENT_ID, TIMESTAMP, TAMPERED_BODY, signer.sign(EVENT_ID, TIMESTAMP, bytes(BODY),
                        List.of(current)), false));
        return fixtures;
    }

    private static String fixture(String secret, String id, long timestamp, String body, String signature,
            boolean expectValid) {
        return """
                {
                  "gitleaks:allow": "synthetic test fixture for the Java signer, not a credential", "secret": %s,
                  "id": %s,
                  "timestamp": %s,
                  "body": %s,
                  "signature": %s,
                  "expectValid": %s
                }
                """.formatted(json(secret), json(id), json(Long.toString(timestamp)), json(body), json(signature),
                expectValid);
    }

    private static String json(String value) {
        return JSON.writeValueAsString(value);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(UTF_8);
    }

    private static Path fixturesDirectory() {
        Path directory = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (directory != null && !Files.exists(directory.resolve("settings.gradle.kts"))) {
            directory = directory.getParent();
        }
        if (directory == null) {
            throw new IllegalStateException("could not find the repository root from "
                    + System.getProperty("user.dir"));
        }
        return directory.resolve("tools/webhook-sink/test/fixtures");
    }
}
