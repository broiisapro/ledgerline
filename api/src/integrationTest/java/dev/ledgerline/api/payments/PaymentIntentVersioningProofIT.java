package dev.ledgerline.api.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import dev.ledgerline.api.outbox.OutboxRelay;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.webhooks.WebhookDispatcher;
import dev.ledgerline.api.webhooks.WebhookEndpointService;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import dev.ledgerline.core.CurrencyCode;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * FR-1.21's two-version proof for a succeeded-and-partially-refunded intent: the same object over
 * HTTP and inside a webhook envelope, rendered as `2026-11-01` (Unix timestamps,
 * `amount_refunded_minor`) and `2027-02-01` (RFC 3339 timestamps, `refunds: {total_minor, count}`);
 * a delivered envelope is byte-identical to the event feed's rendering of the same event.
 */
@AutoConfigureMockMvc
@TestPropertySource(properties = "ledgerline.webhooks.allow-insecure-urls=true")
class PaymentIntentVersioningProofIT extends RefundTestBase {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private WebhookDispatcher dispatcher;

    @Autowired
    private WebhookEndpointService endpoints;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private WebhookEnvelopeRenderer envelopes;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private Clock clock;

    private HttpServer stub;
    private final AtomicReference<String> lastDelivery = new AtomicReference<>();

    @AfterEach
    void stopStub() {
        if (stub != null) {
            stub.stop(0);
        }
    }

    @Test
    void theSameIntentRendersUnderBothVersionsOverHttp() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = refundedIntent(merchant);

        String latest = mockMvc.perform(get("/v1/payment_intents/{id}", intentId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertInstanceOf(String.class, JsonPath.read(latest, "$.created_at"),
                "2027-02-01 renders RFC 3339 timestamps: " + latest);
        assertEquals(2500, (int) JsonPath.read(latest, "$.refunds.total_minor"));
        assertEquals(1, (int) JsonPath.read(latest, "$.refunds.count"));
        assertFalse(latest.contains("amount_refunded_minor"), latest);

        String old = mockMvc.perform(get("/v1/payment_intents/{id}", intentId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2026-11-01"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertInstanceOf(Number.class, JsonPath.read(old, "$.created_at"),
                "2026-11-01 renders Unix timestamps: " + old);
        assertEquals(2500, ((Number) JsonPath.read(old, "$.amount_refunded_minor")).longValue());
        assertFalse(old.contains("\"refunds\""), old);
        assertEquals("partially_refunded", JsonPath.read(old, "$.state"));
    }

    @Test
    void aWebhookEnvelopeRendersTheIntentAtTheEndpointsVersionAndMatchesTheFeed() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String url = startStub();
        endpoints.create(merchant.merchantId(), url, List.of("payment_intent.succeeded"),
                ApiVersion.V_2026_11_01);

        String intentId = refundedIntent(merchant);
        neutralizePendingDeliveries();
        assertTrue(relay.relayBatch() >= 1);
        assertTrue(dispatcher.dispatchDue() >= 1);

        JsonNode delivered = json.readTree(lastDelivery.get());
        assertEquals("2026-11-01", delivered.get("api_version").stringValue());
        assertTrue(delivered.get("created").isNumber(), delivered.toString());
        JsonNode deliveredObject = delivered.get("data").get("object");
        assertTrue(deliveredObject.get("created_at").isNumber(), delivered.toString());
        assertFalse(deliveredObject.has("refunds"), delivered.toString());
        assertEquals(0, deliveredObject.get("amount_refunded_minor").longValue(),
                "the succeeded event was captured before the refund: " + delivered);

        // the refunded intent rendered by the same renderer the dispatcher uses, at both versions
        PaymentIntent refunded = intents.require(merchant.merchantId(), intentId);
        String canonical = json.writeValueAsString(intents.canonicalObject(refunded));

        JsonNode oldObject = json.readTree(envelopes.render("evt_proof_old", "payment_intent.succeeded",
                        canonical, clock.instant(), ApiVersion.V_2026_11_01))
                .get("data").get("object");
        assertTrue(oldObject.get("created_at").isNumber(), oldObject.toString());
        assertFalse(oldObject.has("refunds"), oldObject.toString());
        assertEquals(2500, oldObject.get("amount_refunded_minor").longValue());

        JsonNode latestObject = json.readTree(envelopes.render("evt_proof_latest", "payment_intent.succeeded",
                        canonical, clock.instant(), ApiVersion.LATEST))
                .get("data").get("object");
        assertTrue(latestObject.get("created_at").isTextual(), latestObject.toString());
        assertFalse(latestObject.has("amount_refunded_minor"), latestObject.toString());
        assertEquals(2500, latestObject.get("refunds").get("total_minor").intValue());

        // a delivered payload and the event feed for the same event and version are identical
        String eventId = delivered.get("id").stringValue();
        String feed = mockMvc.perform(get("/v1/events/{id}", eventId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2026-11-01"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode feedObject = json.readTree(feed).get("data").get("object");
        assertEquals(feedObject, deliveredObject,
                "the feed's object and the delivered envelope's object are the same rendering");
    }

    /** Confirmed and partially refunded: the object FR-1.21's proof is about. */
    private String refundedIntent(AuthTestSupport.NewMerchant merchant) {
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
        refunds.create(merchant.merchantId(), intentId, 2500L, "requested_by_customer");
        return intentId;
    }

    /**
     * The test database is shared: whatever an earlier test class left pending would be claimed by
     * {@code dispatchDue()} too (some fixtures store secret blobs that cannot be decrypted), so
     * clear the queue before this test's own delivery is created.
     */
    private void neutralizePendingDeliveries() {
        dsl.update(dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES)
                .set(dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES.STATUS, "failed")
                .set(dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT,
                        (java.time.OffsetDateTime) null)
                .where(dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES.STATUS.eq("pending"))
                .execute();
    }

    private String startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/hook", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            lastDelivery.set(new String(body, StandardCharsets.UTF_8));
            byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        return "http://127.0.0.1:" + stub.getAddress().getPort() + "/hook";
    }
}
