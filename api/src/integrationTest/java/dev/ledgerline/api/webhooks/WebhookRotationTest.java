package dev.ledgerline.api.webhooks;

import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINT_SECRETS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.idempotency.MutableClock;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.db.jooq.tables.OutboxEvents;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Rotating a signing secret must not cost a receiver a delivery. For 24 hours every delivery
 * verifies with the old secret and with the new one, so a receiver can switch whenever it likes;
 * after that only the new one works. The deliveries go to a real HTTP receiver, and time is the
 * mutable clock.
 */
@AutoConfigureMockMvc
// the receiver is a plain HTTP server on this machine
@TestPropertySource(properties = "ledgerline.webhooks.allow-insecure-urls=true")
class WebhookRotationTest extends PostgresIT {

    private static final String TYPE = "payment_intent.succeeded";
    private static final Duration OVERLAP = Duration.ofHours(24);

    @TestConfiguration(proxyBeanMethods = false)
    static class MutableClockConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-10-17T12:00:00Z"), ZoneOffset.UTC);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private MutableClock clock;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private EventPublisher publisher;

    @Autowired
    private WebhookDispatcher dispatcher;

    @Autowired
    private WebhookSigner signer;

    @Autowired
    private WebhookSecretCipher cipher;

    private final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
    private HttpServer receiver;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void setUp() throws IOException {
        merchant = AuthTestSupport.from(context).newMerchant();
        // the database is shared: only this test's deliveries may be due
        dsl.update(WEBHOOK_DELIVERIES)
                .set(WEBHOOK_DELIVERIES.STATUS, WebhookDispatcher.FAILED)
                .set(WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, (OffsetDateTime) null)
                .where(WEBHOOK_DELIVERIES.STATUS.eq(WebhookDispatcher.PENDING))
                .execute();
        receiver = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        receiver.createContext("/", exchange -> {
            received.add(new Received(exchange.getRequestHeaders().getFirst("webhook-id"),
                    Long.parseLong(exchange.getRequestHeaders().getFirst("webhook-timestamp")),
                    exchange.getRequestHeaders().getFirst("webhook-signature"),
                    exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        receiver.start();
    }

    @AfterEach
    void tearDown() {
        receiver.stop(0);
    }

    @Test
    void bothSignaturesVerifyDuringOverlap() throws Exception {
        Endpoint endpoint = createEndpoint();
        String rotated = secretOf(rotate(endpoint.id()));
        clock.advance(OVERLAP.minusSeconds(1));

        Received delivery = deliver(endpoint.id());

        assertEquals(2, delivery.signature().split(" ").length, delivery.signature());
        assertTrue(verifies(delivery, rotated), "a receiver that has switched");
        assertTrue(verifies(delivery, endpoint.secret()), "a receiver that has not switched yet");
    }

    @Test
    void onlyTheNewSecretVerifiesOnceTheOverlapEnds() throws Exception {
        Endpoint endpoint = createEndpoint();
        String rotated = secretOf(rotate(endpoint.id()));
        clock.advance(OVERLAP);

        Received delivery = deliver(endpoint.id());

        assertEquals(1, delivery.signature().split(" ").length, delivery.signature());
        assertTrue(verifies(delivery, rotated));
        assertFalse(verifies(delivery, endpoint.secret()));
    }

    @Test
    void everyReplacedSecretKeepsItsOwnTwentyFourHours() throws Exception {
        Endpoint endpoint = createEndpoint();
        String second = secretOf(rotate(endpoint.id()));
        clock.advance(OVERLAP.dividedBy(2));
        String third = secretOf(rotate(endpoint.id()));

        Received allThree = deliver(endpoint.id());
        assertTrue(verifies(allThree, endpoint.secret()));
        assertTrue(verifies(allThree, second));
        assertTrue(verifies(allThree, third));

        clock.advance(OVERLAP.dividedBy(2));
        Received lastTwo = deliver(endpoint.id());
        assertFalse(verifies(lastTwo, endpoint.secret()));
        assertTrue(verifies(lastTwo, second));
        assertTrue(verifies(lastTwo, third));
    }

    @Test
    void theNewSecretIsShownOnceAndStoredEncrypted() throws Exception {
        Endpoint endpoint = createEndpoint();
        Instant rotatedAt = clock.instant();

        String body = rotate(endpoint.id());

        assertNotEquals(endpoint.secret(), secretOf(body));
        assertEquals(rotatedAt.plus(OVERLAP),
                Instant.parse(JsonPath.<String>read(body, "$.previous_secret_expires_at")));
        mockMvc.perform(get("/v1/webhook_endpoints/" + endpoint.id())
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.secret").doesNotExist())
                .andExpect(jsonPath("$.previous_secret_expires_at").doesNotExist());
        byte[] current = dsl.select(WEBHOOK_ENDPOINTS.SECRET_ENC).from(WEBHOOK_ENDPOINTS)
                .where(WEBHOOK_ENDPOINTS.ID.eq(endpoint.id())).fetchSingle().value1();
        byte[] previous = dsl.select(WEBHOOK_ENDPOINT_SECRETS.SECRET_CIPHERTEXT).from(WEBHOOK_ENDPOINT_SECRETS)
                .where(WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID.eq(endpoint.id())).fetchSingle().value1();
        assertEquals(secretOf(body), WebhookSecrets.encode(cipher.decrypt(current)));
        assertEquals(endpoint.secret(), WebhookSecrets.encode(cipher.decrypt(previous)));
    }

    @Test
    void repeatingTheRequestReplaysTheAnswerInsteadOfRotatingAgain() throws Exception {
        Endpoint endpoint = createEndpoint();
        String key = key();

        String first = body(rotate(endpoint.id(), key).andExpect(status().isOk()));
        String replayed = body(rotate(endpoint.id(), key).andExpect(status().isOk()));

        assertEquals(first, replayed);
        assertEquals(1, dsl.fetchCount(WEBHOOK_ENDPOINT_SECRETS,
                WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID.eq(endpoint.id())));
    }

    @Test
    void anExpiredSecretIsDeletedByTheNextRotation() throws Exception {
        Endpoint endpoint = createEndpoint();
        rotate(endpoint.id());
        clock.advance(OVERLAP);

        rotate(endpoint.id());

        assertEquals(1, dsl.fetchCount(WEBHOOK_ENDPOINT_SECRETS,
                WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID.eq(endpoint.id())));
    }

    @Test
    void theOldApiVersionShowsTheExpiryAsUnixSeconds() throws Exception {
        Endpoint endpoint = createEndpoint();

        mockMvc.perform(rotation(endpoint.id(), key()).header("Ledgerline-Version", "2026-11-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.previous_secret_expires_at")
                        .value(clock.instant().plus(OVERLAP).getEpochSecond()));
    }

    @Test
    void anotherMerchantsEndpointDoesNotExist() throws Exception {
        Endpoint endpoint = createEndpoint();
        merchant = AuthTestSupport.from(context).newMerchant();

        rotate(endpoint.id(), key())
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());

        assertEquals(0, dsl.fetchCount(WEBHOOK_ENDPOINT_SECRETS,
                WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID.eq(endpoint.id())));
    }

    /** What a receiver that knows only this secret decides. */
    private boolean verifies(Received delivery, String secret) {
        return signer.verify(delivery.id(), delivery.timestamp(), delivery.body(), delivery.signature(),
                List.of(WebhookSecrets.decode(secret)));
    }

    /** Dispatches one new event to the endpoint and returns what the receiver got. */
    private Received deliver(String endpointId) {
        String aggregateId = ids.next("pi");
        transactions.inTransaction(() -> publisher.publish(new DomainEvent(TYPE, "payment_intent", aggregateId,
                merchant.merchantId(), Map.of("id", aggregateId), clock.instant())));
        String eventId = dsl.select(OutboxEvents.OUTBOX_EVENTS.ID).from(OutboxEvents.OUTBOX_EVENTS)
                .where(OutboxEvents.OUTBOX_EVENTS.AGGREGATE_ID.eq(aggregateId))
                .fetchSingle().value1();
        dsl.insertInto(WEBHOOK_DELIVERIES)
                .columns(WEBHOOK_DELIVERIES.ID, WEBHOOK_DELIVERIES.ENDPOINT_ID, WEBHOOK_DELIVERIES.EVENT_ID,
                        WEBHOOK_DELIVERIES.STATUS, WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT)
                .values(ids.next("whd"), endpointId, eventId, WebhookDispatcher.PENDING,
                        OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .execute();
        assertEquals(1, dispatcher.dispatchDue());
        Received delivery = received.remove();
        assertEquals(eventId, delivery.id());
        return delivery;
    }

    private Endpoint createEndpoint() throws Exception {
        String body = body(mockMvc.perform(post("/v1/webhook_endpoints")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://localhost:" + receiver.getAddress().getPort()
                                + "/hooks\",\"enabled_events\":[\"" + TYPE + "\"]}"))
                .andExpect(status().isCreated()));
        return new Endpoint(JsonPath.read(body, "$.id"), secretOf(body));
    }

    private String rotate(String endpointId) throws Exception {
        return body(rotate(endpointId, key())
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid()));
    }

    private ResultActions rotate(String endpointId, String key) throws Exception {
        return mockMvc.perform(rotation(endpointId, key));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder rotation(String endpointId,
            String key) {
        return post("/v1/webhook_endpoints/" + endpointId + "/rotate_secret")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", key);
    }

    private static String secretOf(String body) {
        return JsonPath.read(body, "$.secret");
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString();
    }

    private static String key() {
        return "ik-" + UUID.randomUUID();
    }

    private record Endpoint(String id, String secret) {
    }

    private record Received(String id, long timestamp, String signature, byte[] body) {
    }
}
