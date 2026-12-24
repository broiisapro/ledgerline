package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_TRANSITIONS;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Payment intents over HTTP: create, read, list (filters and cursor pagination), cancel, the
 * cross-merchant 404, and the transition API's event publishing and illegal-state problems. Every
 * exchange is validated against the committed contract.
 */
@AutoConfigureMockMvc
class PaymentIntentsIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private PaymentIntents intents;

    @Autowired
    private PaymentConfirmations confirmations;

    @Autowired
    private TransactionHelper transactions;

    @Test
    void createsReadsListsAndCancelsAnIntent() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        String body = mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":10000,\"currency\":\"CAD\",\"description\":\"Order #1042\","
                                + "\"metadata\":{\"order_id\":\"1042\"}}"))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("requires_payment_method"))
                .andExpect(jsonPath("$.amount_minor").value(10000))
                .andExpect(jsonPath("$.refunds.total_minor").value(0))
                .andExpect(jsonPath("$.refunds.count").value(0))
                .andExpect(jsonPath("$.metadata.order_id").value("1042"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        String id = JsonPath.read(body, "$.id");

        mockMvc.perform(get("/v1/payment_intents/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.id").value(id));

        mockMvc.perform(get("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data[0].id").value(id));

        mockMvc.perform(post("/v1/payment_intents/{id}/cancel", id)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Customer abandoned checkout\"}"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("canceled"));

        assertCanceledEventPublished(merchant, id);

        // canceling a canceled intent is an illegal transition with the state and actions spelled out
        mockMvc.perform(post("/v1/payment_intents/{id}/cancel", id)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"))
                .andExpect(jsonPath("$.current_state").value("canceled"))
                .andExpect(jsonPath("$.allowed_actions", hasSize(0)));
    }

    @Test
    void listsWithFiltersAndWalksTheCursor() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(createIntent(merchant, 1000 + i, i % 2 == 0 ? "CAD" : "USD", "filter-test-" + i));
        }

        mockMvc.perform(get("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("currency", "USD"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data", hasSize(2)));

        mockMvc.perform(get("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("q", "filter-test-3"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].id").value(ids.get(3)));

        mockMvc.perform(get("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("status", "canceled"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(0)));

        mockMvc.perform(get("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("created_from", "2000-01-01T00:00:00Z")
                        .param("created_to", "2000-01-02T00:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(0)));

        List<String> walked = new ArrayList<>();
        String cursor = null;
        do {
            var request = get("/v1/payment_intents")
                    .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                    .param("limit", "2");
            if (cursor != null) {
                request = request.param("cursor", cursor);
            }
            String page = mockMvc.perform(request)
                    .andExpect(status().isOk())
                    .andExpect(ContractValidation.valid())
                    .andReturn().getResponse().getContentAsString();
            List<String> pageIds = JsonPath.read(page, "$.data[*].id");
            walked.addAll(pageIds);
            cursor = page.contains("\"next_cursor\"") ? JsonPath.read(page, "$.next_cursor") : null;
        } while (cursor != null);

        assertEquals(5, walked.size(), "every intent is walked exactly once: " + walked);
        assertEquals(5, walked.stream().distinct().count(), "no intent may appear twice: " + walked);
        assertTrue(walked.containsAll(ids));
    }

    @Test
    void unknownQueryFiltersAreBadRequests() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(get("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("status", "not-a-state"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));

        mockMvc.perform(get("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("currency", "XYZ"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }

    @Test
    void anotherMerchantsIntentIsNotFound() throws Exception {
        AuthTestSupport.NewMerchant owner = AuthTestSupport.from(context).newMerchant();
        AuthTestSupport.NewMerchant stranger = AuthTestSupport.from(context).newMerchant();
        String id = createIntent(owner, 1000, "CAD", "private");

        mockMvc.perform(get("/v1/payment_intents/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("not_found"));

        mockMvc.perform(post("/v1/payment_intents/{id}/cancel", id)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization())
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
    }

    @Test
    void theTransitionApiPublishesTheMatchingEventAndRecordsTheTransition() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        PaymentIntent created = intents.create(merchant.merchantId(), 2500, CurrencyCode.CAD,
                "transition test", Map.of());

        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant.merchantId(), created.id(),
                new PaymentConfirmations.ConfirmCommand("pm_test_visa", null, null, null));
        PaymentConfirmations.ChargeCall charge = confirmations.charge(attempt);
        PaymentIntent succeeded = transactions.inTransaction(() -> confirmations.finish(attempt, charge));

        assertEquals(PiState.SUCCEEDED, succeeded.state());
        var events = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(created.id())
                        .and(OUTBOX_EVENTS.AGGREGATE_TYPE.eq("payment_intent")))
                .fetch();
        assertEquals(1, events.size(),
                "confirm has no contract event type; succeed publishes payment_intent.succeeded: " + events);
        assertEquals("payment_intent.succeeded", events.getFirst().get(OUTBOX_EVENTS.TYPE));
        assertEquals(merchant.merchantId().value(), events.getFirst().get(OUTBOX_EVENTS.MERCHANT_ID));
        String canonical = events.getFirst().get(OUTBOX_EVENTS.API_OBJECT).data();
        assertEquals("succeeded", JsonPath.read(canonical, "$.state"),
                "the event's canonical object is the post-transition intent: " + canonical);
        assertEquals(2500, (int) JsonPath.read(canonical, "$.amount_minor"));

        var transitions = dsl.selectFrom(PAYMENT_INTENT_TRANSITIONS)
                .where(PAYMENT_INTENT_TRANSITIONS.PAYMENT_INTENT_ID.eq(created.id()))
                .orderBy(PAYMENT_INTENT_TRANSITIONS.OCCURRED_AT.asc())
                .fetch();
        assertEquals(2, transitions.size());
        assertEquals("requires_payment_method", transitions.get(0).get(PAYMENT_INTENT_TRANSITIONS.FROM_STATUS));
        assertEquals("processing", transitions.get(0).get(PAYMENT_INTENT_TRANSITIONS.TO_STATUS));
        assertEquals("confirm", transitions.get(0).get(PAYMENT_INTENT_TRANSITIONS.ACTION));
        assertEquals("api", transitions.get(0).get(PAYMENT_INTENT_TRANSITIONS.ACTOR));
        assertEquals("processing", transitions.get(1).get(PAYMENT_INTENT_TRANSITIONS.FROM_STATUS));
        assertEquals("succeeded", transitions.get(1).get(PAYMENT_INTENT_TRANSITIONS.TO_STATUS));
        assertEquals("Charge approved", transitions.get(1).get(PAYMENT_INTENT_TRANSITIONS.REASON));

        // the succeeded intent answers an illegal cancel with its state and the actions it allows
        PaymentException illegal = org.junit.jupiter.api.Assertions.assertThrows(PaymentException.class,
                () -> intents.cancel(merchant.merchantId(), created.id(), "too late"));
        assertEquals(PaymentException.Kind.INVALID_STATE_TRANSITION, illegal.kind());
        assertEquals("succeeded", illegal.currentState());
        assertEquals(List.of("refund_partial", "refund_full", "dispute_opened"), illegal.allowedActions());
    }

    private String createIntent(AuthTestSupport.NewMerchant merchant, long amountMinor, String currency,
            String description) throws Exception {
        String body = mockMvc.perform(post("/v1/payment_intents")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount_minor\":" + amountMinor + ",\"currency\":\"" + currency
                                + "\",\"description\":\"" + description + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private void assertCanceledEventPublished(AuthTestSupport.NewMerchant merchant, String id) {
        var event = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.TYPE.eq("payment_intent.canceled")
                        .and(OUTBOX_EVENTS.AGGREGATE_ID.eq(id)))
                .fetchOne();
        assertTrue(event != null, "canceling publishes payment_intent.canceled in the same transaction");
        assertEquals(merchant.merchantId().value(), event.get(OUTBOX_EVENTS.MERCHANT_ID));
        assertEquals("canceled", JsonPath.read(event.get(OUTBOX_EVENTS.API_OBJECT).data(), "$.state"));
    }

    private static String uniqueKey() {
        return "ik-" + UUID.randomUUID();
    }
}
