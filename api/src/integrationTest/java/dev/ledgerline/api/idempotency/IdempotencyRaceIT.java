package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * FR-1.18's classic race: one hundred concurrent identical requests under one key must produce
 * exactly one effect, and every answer must be the one success body or
 * {@code 409 idempotency_request_in_progress}. The handler is held open so the requests genuinely
 * overlap — at least one loser must collide while the winner is still in flight, and only the claim
 * winner may ever run the handler.
 *
 * <p>Real HTTP on a random port (decision G8), because the filter's conflict retry re-dispatches
 * through the servlet container, which a mock chain cannot do.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // the base class's properties, repeated because this annotation replaces it
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false"
})
@Import(IdempotencyTestConfiguration.class)
class IdempotencyRaceIT extends PostgresIT {

    private static final String BODY = "{\"amount_minor\":1234}";

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TestEffectProbe probe;

    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void resetProbe() {
        probe.reset();
    }

    @Test
    void hundredConcurrentSameKeyPostsExactlyOnce() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String key = "race-" + UUID.randomUUID();
        probe.holdFor(400);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(100);
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return post(merchant, key, BODY);
                }));
            }
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }

            assertEquals(1, effectsOf(merchant), "exactly one effect for one key");

            List<Integer> statuses = responses.stream()
                    .map(HttpResponse::statusCode)
                    .toList();
            long succeeded = statuses.stream().filter(status -> status == 200).count();
            long inProgress = statuses.stream().filter(status -> status == 409).count();
            assertEquals(100, succeeded + inProgress, "every response is a success or a 409: " + statuses);
            assertTrue(succeeded >= 1, "the winner answered successfully: " + statuses);
            assertTrue(inProgress >= 1,
                    "real overlap: at least one claim arrived while the winner was in flight: " + statuses);

            Set<String> successBodies = responses.stream()
                    .filter(response -> response.statusCode() == 200)
                    .map(HttpResponse::body)
                    .collect(Collectors.toSet());
            assertEquals(1, successBodies.size(), "every success response is byte-identical: " + successBodies);
            for (HttpResponse<String> response : responses) {
                if (response.statusCode() == 409) {
                    assertTrue(response.body().contains("idempotency_request_in_progress"),
                            "a 409 carries the in-progress code: " + response.body());
                }
            }
            assertTrue(probe.maxInFlight() <= 1,
                    "a claimed key must never run more than one handler; observed " + probe.maxInFlight());

            HttpResponse<String> replayed = post(merchant, key, BODY);
            assertEquals(200, replayed.statusCode());
            assertEquals("true", replayed.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).orElse(null));
            assertEquals(successBodies.iterator().next(), replayed.body(), "the replay is byte-identical");
            assertEquals(1, effectsOf(merchant), "a replay must not add an effect");
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "the race threads must stop");
        }
    }

    @Test
    void theSameKeyWithADifferentBodyIsRejectedAndTheOriginalStillReplays() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String key = "fingerprint-" + UUID.randomUUID();

        HttpResponse<String> first = post(merchant, key, BODY);
        assertEquals(200, first.statusCode());

        HttpResponse<String> mismatch = post(merchant, key, "{\"amount_minor\":9999}");
        assertEquals(422, mismatch.statusCode());
        assertTrue(mismatch.body().contains("idempotency_key_reused"), mismatch.body());

        HttpResponse<String> replay = post(merchant, key, BODY);
        assertEquals(200, replay.statusCode());
        assertEquals(first.body(), replay.body());
        assertEquals(1, effectsOf(merchant));
    }

    @Test
    void aMissingOrMalformedKeyNeverReachesTheHandler() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        HttpResponse<String> missing = send(TestIdempotencyEndpoint.EFFECTS_PATH, merchant.authorization(), null, BODY);
        assertEquals(400, missing.statusCode());
        assertTrue(missing.body().contains("idempotency_key_required"), missing.body());

        HttpResponse<String> malformed = post(merchant, "a key with spaces", BODY);
        assertEquals(400, malformed.statusCode());
        assertTrue(malformed.body().contains("invalid_request"), malformed.body());

        assertEquals(0, effectsOf(merchant));
    }

    private HttpResponse<String> post(AuthTestSupport.NewMerchant merchant, String key, String content)
            throws IOException, InterruptedException {
        return send(TestIdempotencyEndpoint.EFFECTS_PATH, merchant.authorization(), key, content);
    }

    private HttpResponse<String> send(String path, String authorization, String key, String content)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", authorization)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(content));
        if (key != null) {
            request.header(IdempotencyFilter.KEY_HEADER, key);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int effectsOf(AuthTestSupport.NewMerchant merchant) {
        Integer effects = jdbc.queryForObject(
                "select count(*) from accounts where merchant_id = ? and code like ?",
                Integer.class, merchant.merchantId().value(), TestIdempotencyEndpoint.EFFECT_CODE_PREFIX + "%");
        return effects == null ? 0 : effects;
    }
}
