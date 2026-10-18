package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.support.AuthTestSupport;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;

/**
 * FR-1.18's atomicity claim: the stored response commits in the same transaction as the business
 * effect, so a failure after the effect leaves neither; managed mode stores the response in the
 * handler's own final transaction; and a conflict retries the whole request through the ledger's
 * shared retry policy until it succeeds or the budget is exhausted.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false"
})
@Import(IdempotencyTestConfiguration.class)
class IdempotencyAtomicityIT extends PostgresIT {

    private static final String BODY = "{\"amount_minor\":1234}";

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TestEffectProbe probe;

    @Autowired
    private IdempotencyStore store;

    @Autowired
    private MeterRegistry metrics;

    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void resetProbe() {
        probe.reset();
    }

    @Test
    void crashAfterEffectBeforeResponseIsImpossible() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String key = "atomicity-" + UUID.randomUUID();
        probe.failAfterEffect(true);

        HttpResponse<String> failed = post(TestIdempotencyEndpoint.EFFECTS_PATH, merchant, key, BODY);
        assertEquals(500, failed.statusCode(), failed.body());

        assertEquals(0, effectsOf(merchant), "the rolled-back effect must not survive");
        Record row = idempotencyRow(merchant, key);
        assertEquals("in_progress", row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.STATE));
        assertNull(row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.RESPONSE_BODY),
                "no response may be stored for a rolled-back effect");
        assertNull(row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.LOCKED_UNTIL),
                "the failed key must be released for an immediate retry");

        probe.failAfterEffect(false);
        HttpResponse<String> succeeded = post(TestIdempotencyEndpoint.EFFECTS_PATH, merchant, key, BODY);
        assertEquals(200, succeeded.statusCode(), "the same key is reusable after the release");
        assertEquals(1, effectsOf(merchant));

        HttpResponse<String> replayed = post(TestIdempotencyEndpoint.EFFECTS_PATH, merchant, key, BODY);
        assertEquals(200, replayed.statusCode());
        assertEquals("true", replayed.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).orElse(null));
        assertEquals(succeeded.body(), replayed.body());
        assertEquals(1, effectsOf(merchant), "the replay must not add an effect");
    }

    @Test
    void managedModeStoresTheResponseInTheHandlersFinalTransaction() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String key = "managed-" + UUID.randomUUID();

        HttpResponse<String> first = post(TestIdempotencyEndpoint.MANAGED_PATH, merchant, key, BODY);
        assertEquals(200, first.statusCode(), first.body());
        assertEquals(2, effectsOf(merchant), "managed mode commits both of the handler's transactions");
        Record row = idempotencyRow(merchant, key);
        assertEquals("completed", row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.STATE));

        HttpResponse<String> replayed = post(TestIdempotencyEndpoint.MANAGED_PATH, merchant, key, BODY);
        assertEquals(200, replayed.statusCode());
        assertEquals("true", replayed.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).orElse(null));
        assertEquals(first.body(), replayed.body());
        assertEquals(2, effectsOf(merchant), "a replay runs no handler at all");
    }

    @Test
    void aConflictRetriesTheWholeRequestThroughTheSharedRetryPolicy() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String key = "retry-" + UUID.randomUUID();
        probe.injectConflicts(1);

        HttpResponse<String> result = post(TestIdempotencyEndpoint.EFFECTS_PATH, merchant, key, BODY);

        assertEquals(200, result.statusCode(), "the second attempt succeeds: " + result.body());
        assertEquals(1, effectsOf(merchant), "the conflicted attempt's effect was rolled back");
        assertEquals("completed", idempotencyRow(merchant, key)
                .get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.STATE));
        assertTrue(metrics.get("ledgerline.concurrency.retries").counter().count() >= 1.0,
                "the shared policy records that it retried");
    }

    @Test
    void anExhaustedRetryBudgetAnswers503AndReleasesTheKey() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String key = "exhausted-" + UUID.randomUUID();
        probe.injectConflicts(100);

        HttpResponse<String> result = post(TestIdempotencyEndpoint.EFFECTS_PATH, merchant, key, BODY);

        assertEquals(503, result.statusCode(), result.body());
        assertEquals("1", result.headers().firstValue("Retry-After").orElse(null));
        assertTrue(result.body().contains("concurrency_conflict"), result.body());
        assertEquals(0, effectsOf(merchant), "no conflicted attempt may leave an effect behind");
        Record row = idempotencyRow(merchant, key);
        assertEquals("in_progress", row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.STATE));
        assertNull(row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.RESPONSE_BODY), "a 503 is never stored");
        assertNull(row.get(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.LOCKED_UNTIL), "the key is released");

        probe.injectConflicts(0);
        assertEquals(200, post(TestIdempotencyEndpoint.EFFECTS_PATH, merchant, key, BODY).statusCode());
        assertEquals(1, effectsOf(merchant));
    }

    @Test
    void managedModeCompleteOutsideATransactionThrows() {
        assertThrows(IllegalTransactionStateException.class, () -> store.complete(
                new MerchantId("mch_00000000000000000000000000"), "no-such-key",
                new StoredResponse(200, Map.of(), new byte[0])));
    }

    private HttpResponse<String> post(String path, AuthTestSupport.NewMerchant merchant, String key, String content)
            throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", merchant.authorization())
                .header(IdempotencyFilter.KEY_HEADER, key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(content))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private int effectsOf(AuthTestSupport.NewMerchant merchant) {
        Integer effects = jdbc.queryForObject(
                "select count(*) from accounts where merchant_id = ? and code like ?",
                Integer.class, merchant.merchantId().value(), TestIdempotencyEndpoint.EFFECT_CODE_PREFIX + "%");
        return effects == null ? 0 : effects;
    }

    private Record idempotencyRow(AuthTestSupport.NewMerchant merchant, String key) {
        return dsl.selectFrom(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS)
                .where(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.MERCHANT_ID.eq(merchant.merchantId().value())
                        .and(dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS.KEY.eq(key)))
                .fetchOne();
    }
}
