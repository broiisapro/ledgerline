package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * The idempotency key is secret-like client input: it must never appear in a log line, only a hash
 * prefix may identify it (FR-1.18, NoSecretsInLogs). This drives the success, replay and mismatch
 * paths, then scans every log event for the raw key.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false"
})
@Import(IdempotencyTestConfiguration.class)
class NoSecretsInLogsIT extends PostgresIT {

    private static final String BODY = "{\"amount_minor\":1234}";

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

        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try {
            assertEquals(200, post(merchant, key, BODY));
            assertEquals(200, post(merchant, key, BODY));
            assertEquals(422, post(merchant, key, "{\"amount_minor\":9999}"));
        } finally {
            root.detachAppender(appender);
        }

        String logs = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
        assertFalse(logs.contains(key), "the raw key must never be logged:\n" + logs);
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
