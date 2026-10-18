package dev.ledgerline.api.webhooks;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.idempotency.MutableClock;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * FR-1.20's dispatcher against a local HTTP stub on a random port: success, retry-until-success,
 * the full schedule ending in a final failure, auto-disable after five consecutive failures, and a
 * restart between send and record that repeats with the same {@code webhook-id} without losing the
 * delivery. Time is the mutable clock; nothing sleeps on the retry schedule.
 */
@TestPropertySource(properties = {
        "ledgerline.webhooks.dispatcher.batch-size=10"
})
class WebhookDispatcherIT extends PostgresIT {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String SUCCEEDED = "payment_intent.succeeded";
    private static final byte[] SECRET = "an integration-test signing key".getBytes(UTF_8);

    @TestConfiguration(proxyBeanMethods = false)
    static class MutableClockConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-10-17T12:00:00Z"), ZoneOffset.UTC);
        }
    }

    @Autowired
    private WebhookDispatcher dispatcher;

    @Autowired
    private WebhookSigner signer;

    @Autowired
    private WebhookSecretCipher cipher;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private MutableClock clock;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private EventPublisher publisher;

    @Autowired
    private MeterRegistry metrics;

    private MerchantId merchant;
    private RecordingStub stub;

    @BeforeEach
    void setUp() throws IOException {
        merchant = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", merchant.value(), "webhook-it");
        // the test database is shared: neutralise whatever an earlier test class left due and
        // pending, so dispatchDue() only ever claims this test's own deliveries
        dsl.update(WEBHOOK_DELIVERIES)
                .set(WEBHOOK_DELIVERIES.STATUS, WebhookDispatcher.FAILED)
                .set(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, (OffsetDateTime) null)
                .where(WEBHOOK_DELIVERIES.STATUS.eq(WebhookDispatcher.PENDING))
                .execute();
        stub = new RecordingStub();
    }

    @AfterEach
    void tearDown() {
        stub.close();
    }

    @Test
    void aSuccessIsRenderedSignedSentAndRecorded() {
        Endpoint endpoint = endpoint(stub.url(), SUCCEEDED);
        Pending pending = pendingDelivery(endpoint, SUCCEEDED);

        assertEquals(1, dispatcher.dispatchDue());

        RecordingStub.Recorded request = stub.requests().get(0);
        assertEquals(pending.eventId(), request.header("webhook-id"), "the webhook-id is the event id");
        long timestamp = Long.parseLong(request.header("webhook-timestamp"));
        assertTrue(signer.verify(pending.eventId(), timestamp, request.body(),
                request.header("webhook-signature"), List.of(SECRET)), "the signature must verify");
        JsonNode envelope = JSON.readTree(request.body());
        assertEquals(pending.eventId(), envelope.get("id").stringValue());
        assertEquals(SUCCEEDED, envelope.get("type").stringValue());
        assertEquals("2027-02-01", envelope.get("api_version").stringValue());
        assertEquals(1000, envelope.get("data").get("object").get("amount_minor").intValue());

        Record delivery = deliveryRow(pending.deliveryId());
        assertEquals(WebhookDispatcher.DELIVERED, delivery.get(WEBHOOK_DELIVERIES.STATUS));
        assertEquals(1, delivery.get(WEBHOOK_DELIVERIES.ATTEMPT_COUNT));
        assertNull(delivery.get(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT));
        assertNotNull(delivery.get(WEBHOOK_DELIVERIES.LAST_ATTEMPT_AT));
        Record attempt = attemptRow(pending.deliveryId(), 1);
        assertEquals(200, attempt.get(WEBHOOK_ATTEMPTS.STATUS_CODE));
        assertTrue(attempt.get(WEBHOOK_ATTEMPTS.LATENCY_MS) >= 0);
        assertNull(attempt.get(WEBHOOK_ATTEMPTS.ERROR_CLASS));
        assertEquals("ok", attempt.get(WEBHOOK_ATTEMPTS.RESPONSE_EXCERPT));
        assertTrue(metrics.get("ledgerline.webhooks.attempts").tag("outcome", "success").counter().count() >= 1.0,
                "a success increments ledgerline.webhooks.attempts{outcome=success}");
    }

    @Test
    void anEndpointPinnedToAnOlderVersionReceivesThatRendering() {
        Endpoint endpoint = endpointAt(stub.url(), "2026-11-01", SUCCEEDED);
        pendingDelivery(endpoint, SUCCEEDED);

        dispatcher.dispatchDue();

        JsonNode envelope = JSON.readTree(stub.requests().get(0).body());
        assertEquals("2026-11-01", envelope.get("api_version").stringValue());
        assertTrue(envelope.get("created").isNumber(),
                "the legacy version renders timestamps as Unix seconds: " + envelope);
        assertEquals(1000, envelope.get("data").get("object").get("amount_minor").intValue());
    }

    @Test
    void aFailureIsRetriedOnScheduleUntilSuccess() throws Exception {
        Endpoint endpoint = endpoint(stub.url(), SUCCEEDED);
        Pending pending = pendingDelivery(endpoint, SUCCEEDED);
        stub.enqueue(500);

        assertEquals(1, dispatcher.dispatchDue());

        Record first = deliveryRow(pending.deliveryId());
        assertEquals(WebhookDispatcher.PENDING, first.get(WEBHOOK_DELIVERIES.STATUS));
        Instant next = first.get(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT).toInstant();
        assertTrue(!next.isBefore(clock.instant().plusSeconds(4)) && !next.isAfter(clock.instant().plusSeconds(6)),
                "the 5 s retry with +-20 % jitter, got " + next);
        assertEquals(500, attemptRow(pending.deliveryId(), 1).get(WEBHOOK_ATTEMPTS.STATUS_CODE));
        assertTrue(metrics.get("ledgerline.webhooks.attempts").tag("outcome", "server_error").counter().count() >= 1.0,
                "a 5xx increments ledgerline.webhooks.attempts{outcome=server_error}");

        clock.advance(Duration.ofSeconds(7));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            pool.submit(() -> dispatcher.dispatchDue());
            await().atMost(Duration.ofSeconds(5)).until(() -> stub.requests().size() == 2);
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }

        Record second = deliveryRow(pending.deliveryId());
        assertEquals(WebhookDispatcher.DELIVERED, second.get(WEBHOOK_DELIVERIES.STATUS));
        assertEquals(2, second.get(WEBHOOK_DELIVERIES.ATTEMPT_COUNT));
        assertEquals(200, attemptRow(pending.deliveryId(), 2).get(WEBHOOK_ATTEMPTS.STATUS_CODE));
        assertEquals(stub.requests().get(0).header("webhook-id"), stub.requests().get(1).header("webhook-id"));
    }

    @Test
    void theWholeRetryScheduleEndsInAFinalFailure() {
        Endpoint endpoint = endpoint(stub.url(), SUCCEEDED);
        Pending pending = pendingDelivery(endpoint, SUCCEEDED);
        stub.always(500);

        for (int attempt = 1; attempt <= 10; attempt++) {
            assertEquals(1, dispatcher.dispatchDue(), "attempt " + attempt + " must be due");
            if (attempt < 10) {
                clock.advance(Duration.ofDays(2));
            }
        }

        Record delivery = deliveryRow(pending.deliveryId());
        assertEquals(WebhookDispatcher.FAILED, delivery.get(WEBHOOK_DELIVERIES.STATUS));
        assertEquals(10, delivery.get(WEBHOOK_DELIVERIES.ATTEMPT_COUNT));
        assertNull(delivery.get(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT), "a failed delivery is not retried again");
        assertEquals(10, attemptRows(pending.deliveryId()).size());
        assertEquals(1, endpointRow(endpoint.id()).get(WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES));
    }

    @Test
    void fiveConsecutiveFailuresDisableTheEndpointAndPublishTheEvent() {
        Endpoint endpoint = endpoint(stub.url(), SUCCEEDED);
        List<Pending> deliveries = new ArrayList<>();
        for (int i = 0; i < WebhookDispatcher.DISABLE_AFTER_CONSECUTIVE_FAILURES; i++) {
            deliveries.add(pendingDelivery(endpoint, SUCCEEDED));
        }
        stub.always(500);

        for (int round = 1; round <= 10; round++) {
            assertEquals(WebhookDispatcher.DISABLE_AFTER_CONSECUTIVE_FAILURES, dispatcher.dispatchDue(),
                    "round " + round + " must attempt every open delivery");
            if (round < 10) {
                clock.advance(Duration.ofDays(2));
            }
        }

        for (Pending pending : deliveries) {
            assertEquals(WebhookDispatcher.FAILED, deliveryRow(pending.deliveryId()).get(WEBHOOK_DELIVERIES.STATUS));
        }
        Record endpointRow = endpointRow(endpoint.id());
        assertEquals(WebhookDispatcher.DISABLED, endpointRow.get(WEBHOOK_ENDPOINTS.STATUS));
        assertNotNull(endpointRow.get(WEBHOOK_ENDPOINTS.DISABLED_AT));
        assertTrue(endpointRow.get(WEBHOOK_ENDPOINTS.CONSECUTIVE_FAILURES)
                >= WebhookDispatcher.DISABLE_AFTER_CONSECUTIVE_FAILURES);
        Record disabledEvent = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.TYPE.eq("endpoint.disabled")
                        .and(OUTBOX_EVENTS.AGGREGATE_ID.eq(endpoint.id())))
                .fetchOne();
        assertNotNull(disabledEvent, "disabling must publish an endpoint.disabled event");
        assertEquals(merchant.value(), disabledEvent.get(OUTBOX_EVENTS.MERCHANT_ID));

        // once disabled, the endpoint is out of the fan-out: a new delivery is never claimed
        pendingDelivery(endpoint, SUCCEEDED);
        int sentBefore = stub.requests().size();
        dispatcher.dispatchDue();
        assertEquals(sentBefore, stub.requests().size(), "a disabled endpoint must not be delivered to");
    }

    @Test
    void aRestartBetweenSendAndRecordRepeatsWithTheSameWebhookIdAndLosesNothing() {
        Endpoint endpoint = endpoint(stub.url(), SUCCEEDED);
        Pending pending = pendingDelivery(endpoint, SUCCEEDED);

        List<WebhookDispatcher.ClaimedDelivery> claimed = dispatcher.claimDue();
        assertEquals(1, claimed.size());
        assertTrue(dispatcher.attempt(claimed.get(0)).succeeded(), "the attempt reached the stub");
        // the process dies here: nothing was recorded, but the claim lease holds the row for now
        assertEquals(1, stub.requests().size());
        Record afterCrash = deliveryRow(pending.deliveryId());
        assertEquals(WebhookDispatcher.PENDING, afterCrash.get(WEBHOOK_DELIVERIES.STATUS));
        assertTrue(afterCrash.get(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT).toInstant().isAfter(clock.instant()));

        clock.advance(WebhookDispatcher.CLAIM_LEASE.plusSeconds(1));
        dispatcher.dispatchDue();
        await().atMost(Duration.ofSeconds(5)).until(() -> stub.requests().size() == 2);

        RecordingStub.Recorded first = stub.requests().get(0);
        RecordingStub.Recorded second = stub.requests().get(1);
        assertEquals(first.header("webhook-id"), second.header("webhook-id"),
                "a repeat carries the same webhook-id so consumers can dedupe");
        assertEquals(WebhookDispatcher.DELIVERED, deliveryRow(pending.deliveryId()).get(WEBHOOK_DELIVERIES.STATUS));
        assertEquals(1, attemptRows(pending.deliveryId()).size(),
                "only the recorded attempt exists; the lost one is repeated, not duplicated");
    }

    private Endpoint endpoint(String url, String... subscribedTypes) {
        return endpointAt(url, "2027-02-01", subscribedTypes);
    }

    private Endpoint endpointAt(String url, String apiVersion, String... subscribedTypes) {
        String id = ids.next("whe");
        dsl.insertInto(WEBHOOK_ENDPOINTS)
                .columns(WEBHOOK_ENDPOINTS.ID, WEBHOOK_ENDPOINTS.MERCHANT_ID, WEBHOOK_ENDPOINTS.URL,
                        WEBHOOK_ENDPOINTS.ENABLED_EVENTS, WEBHOOK_ENDPOINTS.API_VERSION, WEBHOOK_ENDPOINTS.STATUS,
                        WEBHOOK_ENDPOINTS.SECRET_ENC)
                .values(id, merchant.value(), url, subscribedTypes, apiVersion, WebhookDispatcher.ACTIVE,
                        cipher.encrypt(SECRET))
                .execute();
        return new Endpoint(id, SECRET);
    }

    private Pending pendingDelivery(Endpoint endpoint, String type) {
        String aggregateId = ids.next("pi");
        transactions.inTransaction(() -> publisher.publish(new DomainEvent(type, "payment_intent", aggregateId,
                merchant, Map.of("id", aggregateId, "amount_minor", 1000, "state", "succeeded"), clock.instant())));
        String eventId = dsl.select(OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(aggregateId))
                .fetchOne(OUTBOX_EVENTS.ID);
        String deliveryId = ids.next("whd");
        dsl.insertInto(WEBHOOK_DELIVERIES)
                .columns(WEBHOOK_DELIVERIES.ID, WEBHOOK_DELIVERIES.ENDPOINT_ID, WEBHOOK_DELIVERIES.EVENT_ID,
                        WEBHOOK_DELIVERIES.STATUS, WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT)
                .values(deliveryId, endpoint.id(), eventId, WebhookDispatcher.PENDING,
                        OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .execute();
        return new Pending(eventId, deliveryId);
    }

    private Record deliveryRow(String deliveryId) {
        Record row = dsl.selectFrom(WEBHOOK_DELIVERIES).where(WEBHOOK_DELIVERIES.ID.eq(deliveryId)).fetchOne();
        assertNotNull(row, "delivery " + deliveryId + " must exist");
        return row;
    }

    private Record attemptRow(String deliveryId, int attemptNo) {
        Record row = dsl.selectFrom(WEBHOOK_ATTEMPTS)
                .where(WEBHOOK_ATTEMPTS.DELIVERY_ID.eq(deliveryId).and(WEBHOOK_ATTEMPTS.ATTEMPT_NO.eq(attemptNo)))
                .fetchOne();
        assertNotNull(row, "attempt " + attemptNo + " of " + deliveryId + " must exist");
        return row;
    }

    private List<Record> attemptRows(String deliveryId) {
        return dsl.selectFrom(WEBHOOK_ATTEMPTS).where(WEBHOOK_ATTEMPTS.DELIVERY_ID.eq(deliveryId)).fetch();
    }

    private Record endpointRow(String endpointId) {
        Record row = dsl.selectFrom(WEBHOOK_ENDPOINTS).where(WEBHOOK_ENDPOINTS.ID.eq(endpointId)).fetchOne();
        assertNotNull(row, "endpoint " + endpointId + " must exist");
        return row;
    }

    private record Endpoint(String id, byte[] secret) {
    }

    private record Pending(String eventId, String deliveryId) {
    }

    /** A local HTTP stub on a random port (decision G8), with a queue of responses per request. */
    private static final class RecordingStub implements AutoCloseable {

        private final HttpServer server;
        private final List<Recorded> requests = new CopyOnWriteArrayList<>();
        private final Queue<Integer> queuedStatuses = new ConcurrentLinkedQueue<>();
        private volatile int defaultStatus = 200;

        RecordingStub() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/hook", exchange -> {
                byte[] body = exchange.getRequestBody().readAllBytes();
                requests.add(new Recorded(exchange.getRequestHeaders(), body));
                int status = Optional.ofNullable(queuedStatuses.poll()).orElse(defaultStatus);
                byte[] response = (status >= 400 ? "error" : "ok").getBytes(UTF_8);
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
        }

        List<Recorded> requests() {
            return requests;
        }

        void enqueue(int status) {
            queuedStatuses.add(status);
        }

        void always(int status) {
            defaultStatus = status;
        }

        @Override
        public void close() {
            server.stop(0);
        }

        record Recorded(Headers headers, byte[] body) {

            String header(String name) {
                return headers.getFirst(name);
            }
        }
    }
}
