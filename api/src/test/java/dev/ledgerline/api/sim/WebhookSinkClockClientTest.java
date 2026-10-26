package dev.ledgerline.api.sim;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The demo clock's optional arm to the reference webhook consumer (decision K45): the advance
 * reports the new instant as {@code {"now": ...}} to {@code PUT /config/clock}, and a sink that is
 * down or misconfigured is a logged non-event rather than a failed demo action.
 */
class WebhookSinkClockClientTest {

    private static final Instant ADVANCED = Instant.parse("2026-11-16T09:30:00Z");

    @Test
    void sendsTheAdvancedInstantToTheSinkClock() throws Exception {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer sink = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sink.createContext("/config/clock", exchange -> {
            method.set(exchange.getRequestMethod());
            path.set(exchange.getRequestURI().getPath());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] answer = "{\"configured\":true,\"offset_ms\":0}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        sink.start();
        try {
            WebhookSinkClockClient client = WebhookSinkClockClient.at(
                    "http://127.0.0.1:" + sink.getAddress().getPort() + "/", Duration.ofSeconds(1));
            client.moveTo(ADVANCED);
        } finally {
            sink.stop(0);
        }

        assertEquals("PUT", method.get());
        assertEquals("/config/clock", path.get());
        assertEquals(ADVANCED.toString(), JsonMapper.builder().build().readTree(body.get()).get("now").asString());
        assertDoesNotThrow(() -> {
            // a blank setting disables the arm entirely
            WebhookSinkClockClient.disabled().moveTo(ADVANCED);
            WebhookSinkClockClient.at("  ", Duration.ofSeconds(1)).moveTo(ADVANCED);
        });
    }

    @Test
    void aSinkThatIsDownOrMalformedNeverFailsTheAdvance() throws Exception {
        int closedPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }

        assertDoesNotThrow(() -> WebhookSinkClockClient
                .at("http://127.0.0.1:" + closedPort, Duration.ofMillis(250))
                .moveTo(ADVANCED));
        assertDoesNotThrow(() -> WebhookSinkClockClient.at("not a url", Duration.ofSeconds(1))
                .moveTo(ADVANCED));
    }
}
