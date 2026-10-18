package dev.ledgerline.api.webhooks;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Contract-validated integration tests for {@code /v1/webhook_endpoints*} (FR-1.20): the secret is
 * returned exactly once and stored encrypted, updates map to the contract's vocabulary, deliveries
 * come with their attempts, a manual retry reuses the same event id, and another merchant's objects
 * are invisible.
 */
@AutoConfigureMockMvc
class WebhookEndpointsIT extends PostgresIT {

    private static final String CREATE_BODY = """
            {"url":"https://merchant.example.test/hooks/ledgerline",
             "enabled_events":["payment_intent.succeeded","refund.succeeded"]}
            """;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private Clock clock;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private EventPublisher publisher;

    @Autowired
    private WebhookSecretCipher cipher;

    @Test
    void createReturnsTheSecretOnceAndNeitherListNorGetShowItAgain() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        MvcResult created = mockMvc.perform(post("/v1/webhook_endpoints")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CREATE_BODY))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.id", startsWith("whe_")))
                .andExpect(jsonPath("$.status").value("enabled"))
                .andExpect(jsonPath("$.api_version").value("2027-02-01"))
                .andExpect(jsonPath("$.secret", startsWith("whsec_")))
                .andExpect(jsonPath("$.created_at").exists())
                .andReturn();
        String endpointId = com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        String secret = com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.secret");

        Record stored = dsl.selectFrom(WEBHOOK_ENDPOINTS).where(WEBHOOK_ENDPOINTS.ID.eq(endpointId)).fetchOne();
        assertNotNull(stored, "the endpoint must be stored");
        assertTrue(stored.get(WEBHOOK_ENDPOINTS.SECRET_ENC).length > 20,
                "the stored secret is ciphertext, not the whsec_ string");
        assertTrue(!new String(stored.get(WEBHOOK_ENDPOINTS.SECRET_ENC)).contains(secret),
                "the plaintext secret must never be stored");
        assertEquals(secret, WebhookSecrets.encode(cipher.decrypt(stored.get(WEBHOOK_ENDPOINTS.SECRET_ENC))),
                "the stored value decrypts to the exact secret that was returned once");

        mockMvc.perform(get("/v1/webhook_endpoints")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data[0].id").value(endpointId))
                .andExpect(jsonPath("$.data[0].secret").doesNotExist());

        mockMvc.perform(get("/v1/webhook_endpoints/{id}", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.secret").doesNotExist());
    }

    @Test
    void updateChangesTheUrlSubscriptionsAndEnabledFlag() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String endpointId = createEndpoint(merchant);

        mockMvc.perform(patch("/v1/webhook_endpoints/{id}", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"url":"https://merchant.example.test/hooks/v2",
                                 "enabled_events":["payment_intent.failed"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.url").value("https://merchant.example.test/hooks/v2"))
                .andExpect(jsonPath("$.enabled_events[0]").value("payment_intent.failed"));

        mockMvc.perform(patch("/v1/webhook_endpoints/{id}", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.status").value("disabled"));

        mockMvc.perform(patch("/v1/webhook_endpoints/{id}", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("enabled"));

        mockMvc.perform(patch("/v1/webhook_endpoints/{id}", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }

    @Test
    void deliveriesListWithTheirAttemptsAndAManualRetryReusesTheEventId() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String endpointId = createEndpoint(merchant);
        String eventId = seedEvent(merchant.merchantId(), "payment_intent.succeeded");
        String deliveryId = seedDelivery(endpointId, eventId);

        mockMvc.perform(get("/v1/webhook_endpoints/{id}/deliveries", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data[0].id").value(deliveryId))
                .andExpect(jsonPath("$.data[0].event_id").value(eventId))
                .andExpect(jsonPath("$.data[0].status").value("succeeded"))
                .andExpect(jsonPath("$.data[0].attempt_count").value(1))
                .andExpect(jsonPath("$.data[0].delivered_at").exists())
                .andExpect(jsonPath("$.data[0].attempts[0].attempt").value(1))
                .andExpect(jsonPath("$.data[0].attempts[0].status_code").value(204));

        MvcResult retried = mockMvc.perform(post("/v1/webhook_deliveries/{id}/retry", deliveryId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key()))
                .andExpect(status().isAccepted())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.status").value("pending"))
                .andExpect(jsonPath("$.next_attempt_at").exists())
                .andReturn();
        assertEquals(eventId,
                com.jayway.jsonpath.JsonPath.read(retried.getResponse().getContentAsString(), "$.event_id"),
                "a retry keeps the event id, which is the webhook-id receivers dedupe on");

        mockMvc.perform(post("/v1/webhook_deliveries/{id}/retry", deliveryId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"));
    }

    @Test
    void deliveriesCanBeFilteredByStatusAndPaged() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String endpointId = createEndpoint(merchant);
        seedDelivery(endpointId, seedEvent(merchant.merchantId(), "payment_intent.succeeded"));
        String second = seedDelivery(endpointId, seedEvent(merchant.merchantId(), "refund.succeeded"));

        mockMvc.perform(get("/v1/webhook_endpoints/{id}/deliveries", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("status", "succeeded")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(second))
                .andExpect(jsonPath("$.next_cursor").isNotEmpty())
                .andExpect(jsonPath("$.data[0].status").value("succeeded"));

        mockMvc.perform(get("/v1/webhook_endpoints/{id}/deliveries", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("status", "failed"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void anotherMerchantsObjectsAreNotFound() throws Exception {
        AuthTestSupport.NewMerchant owner = AuthTestSupport.from(context).newMerchant();
        AuthTestSupport.NewMerchant stranger = AuthTestSupport.from(context).newMerchant();
        String endpointId = createEndpoint(owner);
        String deliveryId = seedDelivery(endpointId, seedEvent(owner.merchantId(), "payment_intent.succeeded"));

        mockMvc.perform(get("/v1/webhook_endpoints/{id}", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mockMvc.perform(patch("/v1/webhook_endpoints/{id}", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/v1/webhook_endpoints/{id}/deliveries", endpointId)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization()))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/v1/webhook_deliveries/{id}/retry", deliveryId)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization())
                        .header("Idempotency-Key", key()))
                .andExpect(status().isNotFound());
    }

    @Test
    void invalidRequestsAreRejectedBeforeAnythingIsStored() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(post("/v1/webhook_endpoints")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://plain.example.test/hook\",\"enabled_events\":[\"payment_intent.succeeded\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));

        mockMvc.perform(post("/v1/webhook_endpoints")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://m.example.test/hook\",\"enabled_events\":[\"not.a.type\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));

        mockMvc.perform(post("/v1/webhook_endpoints")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://m.example.test/hook\",\"enabled_events\":[\"refund.succeeded\"],"
                                + "\"api_version\":\"2025-01-01\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("unknown_api_version"));

        mockMvc.perform(post("/v1/webhook_endpoints")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CREATE_BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("idempotency_key_required"));

        assertEquals(0, dsl.fetchCount(WEBHOOK_ENDPOINTS,
                WEBHOOK_ENDPOINTS.MERCHANT_ID.eq(merchant.merchantId().value())));
    }

    private String createEndpoint(AuthTestSupport.NewMerchant merchant) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/webhook_endpoints")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CREATE_BODY))
                .andExpect(status().isCreated())
                .andReturn();
        return com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private String seedEvent(MerchantId merchant, String type) {
        String aggregateId = ids.next("pi");
        transactions.inTransaction(() -> publisher.publish(new DomainEvent(type, "payment_intent", aggregateId,
                merchant, Map.of("id", aggregateId, "amount_minor", 1000, "state", "succeeded"), clock.instant())));
        return dsl.select(OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(aggregateId))
                .fetchOne(OUTBOX_EVENTS.ID);
    }

    /** A delivered delivery with one logged attempt, as the dispatcher would leave it. */
    private String seedDelivery(String endpointId, String eventId) {
        String deliveryId = ids.next("whd");
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        dsl.insertInto(WEBHOOK_DELIVERIES)
                .columns(WEBHOOK_DELIVERIES.ID, WEBHOOK_DELIVERIES.ENDPOINT_ID, WEBHOOK_DELIVERIES.EVENT_ID,
                        WEBHOOK_DELIVERIES.STATUS, WEBHOOK_DELIVERIES.ATTEMPT_COUNT,
                        WEBHOOK_DELIVERIES.LAST_ATTEMPT_AT, WEBHOOK_DELIVERIES.CREATED_AT)
                .values(deliveryId, endpointId, eventId, "delivered", 1, now, now)
                .execute();
        dsl.insertInto(WEBHOOK_ATTEMPTS)
                .columns(WEBHOOK_ATTEMPTS.ID, WEBHOOK_ATTEMPTS.DELIVERY_ID, WEBHOOK_ATTEMPTS.ATTEMPT_NO,
                        WEBHOOK_ATTEMPTS.REQUESTED_AT, WEBHOOK_ATTEMPTS.STATUS_CODE, WEBHOOK_ATTEMPTS.LATENCY_MS)
                .values(ids.next("wha"), deliveryId, 1, now, 204, 12)
                .execute();
        return deliveryId;
    }

    private static String key() {
        return "whe-it-" + UUID.randomUUID();
    }
}
