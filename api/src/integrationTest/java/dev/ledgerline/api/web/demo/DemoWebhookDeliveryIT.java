package dev.ledgerline.api.web.demo;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.auth.AccountDirectory;
import dev.ledgerline.api.auth.UserAccount;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.outbox.OutboxRelay;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.webhooks.WebhookDispatcher;
import java.util.Arrays;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The hosted demo's signed webhook deliveries (issue #158). A demo epoch registers an endpoint that
 * points back at the service's own embedded sink, so a cold hosted demo shows real, verified
 * deliveries without a second container or manual setup.
 *
 * <p>The test runs on a real random port because the dispatcher's delivery is a real HTTP call back
 * into this process; the sink verifies the signature against the endpoint's stored secret with the
 * demo clock's five-minute tolerance. The demo login is a test-specific address so the auto-seeded
 * epoch is this context's own (the canonical demo login is shared with the other demo suites on the
 * one Testcontainers database).
 */
@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Background workers poll a database shared by every integration test class in the JVM, so
        // they stay off and this class drives the relay and dispatcher directly (decision K22).
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false",
        "ledgerline.payments.recovery.enabled=false",
        "ledgerline.recon.scheduler.enabled=false",
        "ledgerline.payouts.scheduler.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=2",
        // demo mode with the hosted configuration: auto-seed on, the embedded sink on, and the
        // local HTTP origin accepted because this test's service is http://localhost:<port>
        "ledgerline.sim.enabled=true",
        "ledgerline.demo.auto-seed=true",
        "ledgerline.demo.email=demo-webhooks@ledgerline.test",
        "ledgerline.webhooks.allow-insecure-urls=true"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DemoWebhookDeliveryIT extends PostgresIT {

    private static final String DEMO_EMAIL = "demo-webhooks@ledgerline.test";
    private static final String DEMO_PASSWORD = DemoProperties.DEFAULT_PASSWORD;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private AccountDirectory directory;

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private WebhookDispatcher dispatcher;

    @LocalServerPort
    private int port;

    @Test
    @Order(1)
    void theAutoSeededEpochDeliversAVerifiedPaymentEvent() throws Exception {
        MerchantId merchant = demoMerchant();
        Record endpoint = onlyEndpointOf(merchant);
        assertEquals("http://localhost:" + port + "/demo/webhook-sink", endpoint.get(WEBHOOK_ENDPOINTS.URL),
                "the epoch registers the embedded sink on the service's own origin");
        assertEquals(12, endpoint.get(WEBHOOK_ENDPOINTS.ENABLED_EVENTS).length,
                "every contract event type is subscribed: " + Arrays.toString(endpoint.get(WEBHOOK_ENDPOINTS.ENABLED_EVENTS)));

        AuthTestSupport.LoggedIn session = loginDemo();
        // the seeded demo clock runs about a month ahead; a verifier reading the wall clock would
        // reject the delivery's timestamp as stale, so the check must use the injected clock
        advanceClock(session, 30L * 24 * 3600);
        String intentId = createIntent(session, 4321);
        confirm(session, intentId);

        deliverEverything();

        String eventId = dsl.select(OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(intentId)
                        .and(OUTBOX_EVENTS.TYPE.eq("payment_intent.succeeded")))
                .fetchOne(OUTBOX_EVENTS.ID);
        assertNotNull(eventId, "the confirmed payment published its succeeded event");
        assertEquals("delivered", deliveryOf(eventId).get(WEBHOOK_DELIVERIES.STATUS));
        assertEquals(endpoint.get(WEBHOOK_ENDPOINTS.ID),
                deliveryOf(eventId).get(WEBHOOK_DELIVERIES.ENDPOINT_ID));

        JsonNode received = receivedDeliveries(session);
        JsonNode delivery = deliveryNamed(received, eventId);
        assertNotNull(delivery, "the embedded sink recorded the event: " + received);
        assertTrue(delivery.get("verified").booleanValue(),
                "the Standard Webhooks signature verifies against the endpoint's stored secret");
        assertEquals("payment_intent.succeeded",
                json.readTree(delivery.get("body").stringValue()).get("type").stringValue());
    }

    @Test
    @Order(2)
    void aResetEpochGetsItsOwnEndpointAndDeliversToIt() throws Exception {
        AuthTestSupport.LoggedIn session = loginDemo();
        MerchantId before = demoMerchant();
        String previousEndpoint = onlyEndpointOf(before).get(WEBHOOK_ENDPOINTS.ID);

        MvcResult reset = mockMvc.perform(withSession(post("/sim-control/demo/reset"), session))
                .andExpect(status().isOk())
                .andReturn();
        MerchantId after = MerchantId.of(json.readTree(reset.getResponse().getContentAsString())
                .get("merchant_id").stringValue());
        assertNotEquals(before, after);

        Record newEndpoint = onlyEndpointOf(after);
        assertNotEquals(previousEndpoint, newEndpoint.get(WEBHOOK_ENDPOINTS.ID),
                "the reset epoch registers its own endpoint, not the previous epoch's");
        assertEquals("http://localhost:" + port + "/demo/webhook-sink", newEndpoint.get(WEBHOOK_ENDPOINTS.URL));
        assertEquals(12, newEndpoint.get(WEBHOOK_ENDPOINTS.ENABLED_EVENTS).length);

        deliverEverything();

        String eventId = dsl.select(OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.MERCHANT_ID.eq(after.value())
                        .and(OUTBOX_EVENTS.TYPE.eq("payment_intent.succeeded")))
                .orderBy(OUTBOX_EVENTS.SEQ.desc())
                .limit(1)
                .fetchOne(OUTBOX_EVENTS.ID);
        assertNotNull(eventId, "the reset epoch seeded payments that published events");
        assertEquals("delivered", deliveryOf(eventId).get(WEBHOOK_DELIVERIES.STATUS));
        assertEquals(newEndpoint.get(WEBHOOK_ENDPOINTS.ID),
                deliveryOf(eventId).get(WEBHOOK_DELIVERIES.ENDPOINT_ID));

        JsonNode delivery = deliveryNamed(receivedDeliveries(session), eventId);
        assertNotNull(delivery, "the reset epoch's event reached the embedded sink");
        assertTrue(delivery.get("verified").booleanValue());
    }

    /** Drives the relay and the dispatcher until the queue is empty; both workers are off. */
    private void deliverEverything() {
        while (relay.relayBatch() > 0) {
            // the relay batches; keep going until every pending outbox row is fanned out
        }
        while (dispatcher.dispatchDue() > 0) {
            // one batch per call; a delivered attempt is never due again
        }
    }

    private MerchantId demoMerchant() {
        UserAccount demo = directory.findByEmail(DEMO_EMAIL)
                .orElseThrow(() -> new AssertionError("the auto-seeded demo login is missing"));
        return demo.merchantId();
    }

    private AuthTestSupport.LoggedIn loginDemo() throws Exception {
        return AuthTestSupport.from(context).login(mockMvc,
                new AuthTestSupport.NewMerchant(demoMerchant(), DEMO_EMAIL, DEMO_PASSWORD, ""));
    }

    private Record onlyEndpointOf(MerchantId merchant) {
        var endpoints = dsl.selectFrom(WEBHOOK_ENDPOINTS)
                .where(WEBHOOK_ENDPOINTS.MERCHANT_ID.eq(merchant.value()))
                .fetch();
        assertEquals(1, endpoints.size(), "one endpoint per demo epoch, got " + endpoints.size());
        return endpoints.getFirst();
    }

    private Record deliveryOf(String eventId) {
        Record delivery = dsl.selectFrom(WEBHOOK_DELIVERIES)
                .where(WEBHOOK_DELIVERIES.EVENT_ID.eq(eventId))
                .fetchOne();
        assertNotNull(delivery, "the event was fanned out to a delivery");
        return delivery;
    }

    private String createIntent(AuthTestSupport.LoggedIn session, long amountMinor) throws Exception {
        MvcResult result = mockMvc.perform(withSession(post("/v1/payment_intents"), session)
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"CAD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return json.readTree(result.getResponse().getContentAsString()).get("id").stringValue();
    }

    private void confirm(AuthTestSupport.LoggedIn session, String intentId) throws Exception {
        mockMvc.perform(withSession(post("/v1/payment_intents/" + intentId + "/confirm"), session)
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"pm_test_visa\"}"))
                .andExpect(status().isOk());
    }

    private void advanceClock(AuthTestSupport.LoggedIn session, long seconds) throws Exception {
        mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":" + seconds + "}"))
                .andExpect(status().isOk());
    }

    private JsonNode receivedDeliveries(AuthTestSupport.LoggedIn session) throws Exception {
        MvcResult result = mockMvc.perform(withSession(get("/demo/webhook-sink/received"), session))
                .andExpect(status().isOk())
                .andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }

    private static JsonNode deliveryNamed(JsonNode received, String eventId) {
        for (JsonNode delivery : received.get("deliveries")) {
            if (eventId.equals(delivery.path("webhook_id").stringValue())) {
                return delivery;
            }
        }
        return null;
    }

    private static String uniqueKey() {
        return "ik_" + UUID.randomUUID().toString().replace("-", "");
    }
}
