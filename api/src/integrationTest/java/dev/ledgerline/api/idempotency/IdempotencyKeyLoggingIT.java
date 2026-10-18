package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.LogCapture;
import dev.ledgerline.api.web.IdempotencyKeyLoggingFilter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * FR-1.18's no-secrets rule for the idempotency key: it is client-chosen, credential-shaped input,
 * so it must never appear in a log line — only a hash prefix may identify it (FR-1.30). This drives
 * the success, replay and mismatch paths of the filter and scans every captured message and its
 * logging context with the shared {@link LogCapture}; {@link IdempotencyKeyLoggingFilter} is what
 * puts the hashed key into the context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false"
})
@Import(IdempotencyTestConfiguration.class)
class IdempotencyKeyLoggingIT extends PostgresIT {

    private static final String BODY = "{\"amount_minor\":1234}";

    @RegisterExtension
    final LogCapture logs = new LogCapture();

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private TestEffectProbe probe;

    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void resetProbe() {
        probe.reset();
    }

    @Test
    void theRawIdempotencyKeyNeverAppearsInLogs() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String key = "opaque-key-" + UUID.randomUUID();

        // a failure logs an error line, so there is a captured event to inspect
        probe.failAfterEffect(true);
        assertEquals(500, post(merchant, key, BODY));
        probe.failAfterEffect(false);
        assertEquals(200, post(merchant, key, BODY));
        assertEquals(200, post(merchant, key, BODY));
        assertEquals(422, post(merchant, key, "{\"amount_minor\":9999}"));

        assertFalse(logs.text().contains(key), "the raw key must never be logged:\n" + logs.text());
        String hashed = IdempotencyKeyLoggingFilter.hashPrefix(key);
        assertTrue(logs.contexts().stream().anyMatch(context -> hashed.equals(context.get("idempotency_key"))),
                "log lines are correlated by the hashed key instead:\n" + logs.text());
    }

    private int post(AuthTestSupport.NewMerchant merchant, String key, String content)
            throws IOException, InterruptedException {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + TestIdempotencyEndpoint.EFFECTS_PATH))
                .header("Authorization", merchant.authorization())
                .header(IdempotencyFilter.KEY_HEADER, key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(content))
                .build(), HttpResponse.BodyHandlers.ofString());
        return response.statusCode();
    }
}
