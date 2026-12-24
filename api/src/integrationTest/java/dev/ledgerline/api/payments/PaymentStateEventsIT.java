package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.processor.ProcessorClient.RefundOutcome;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every transaction that changes a payment leaves one internal event with the state it committed,
 * for readers that keep a copy. Merchants never see these events.
 */
@AutoConfigureMockMvc
class PaymentStateEventsIT extends RefundTestBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private ApplicationContext context;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private MockMvc mockMvc;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void aMerchantWithFunds() {
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
    }

    @Test
    void everyTransactionLeavesOneEventWithTheStateItCommitted() {
        String id = intents.create(merchant.merchantId(), 10_000, CurrencyCode.CAD, "state", Map.of("order", "7")).id();
        assertStates(id, "requires_payment_method");

        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant.merchantId(), id,
                new PaymentConfirmations.ConfirmCommand("pm_test_visa", null, null, null));
        assertStates(id, "requires_payment_method", "processing");

        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        transactions.inTransaction(() -> confirmations.finish(attempt, call));
        assertStates(id, "requires_payment_method", "processing", "succeeded");

        Refunds.RefundPreparation refund = refunds.prepare(merchant.merchantId(), id, 2_500L, null);
        assertStates(id, "requires_payment_method", "processing", "succeeded", "succeeded");
        transactions.inTransaction(() -> refunds.finish(refund,
                new Refunds.RefundCall(new RefundOutcome.Approved("rf_" + UUID.randomUUID(), 0), 5)));
        assertStates(id, "requires_payment_method", "processing", "succeeded", "succeeded", "partially_refunded");

        // the refund's row changes after the payment's, and its count is part of the state
        Refunds.RefundPreparation declined = refunds.prepare(merchant.merchantId(), id, 1_000L, null);
        transactions.inTransaction(() -> refunds.finish(declined,
                new Refunds.RefundCall(new RefundOutcome.Declined("do_not_honor"), 5)));
        assertStates(id, "requires_payment_method", "processing", "succeeded", "succeeded", "partially_refunded",
                "partially_refunded", "partially_refunded");
    }

    @Test
    void aTransactionThatFailsLeavesNoEvent() {
        String id = intents.create(merchant.merchantId(), 10_000, CurrencyCode.CAD, "state", Map.of()).id();
        try {
            transactions.inTransaction(() -> {
                intents.cancel(merchant.merchantId(), id, null);
                throw new IllegalStateException("after the change");
            });
        } catch (IllegalStateException expected) {
            // rolled back
        }
        assertStates(id, "requires_payment_method");
    }

    @Test
    void theEventFeedDoesNotShowThem() throws Exception {
        String id = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        String hidden = dsl.select(OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(id).and(OUTBOX_EVENTS.AGGREGATE_TYPE.eq("payment_intent_state")))
                .limit(1)
                .fetchSingle(OUTBOX_EVENTS.ID);

        mockMvc.perform(get("/v1/events").header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data[*].type", Matchers.contains("payment_intent.succeeded")));
        mockMvc.perform(get("/v1/events/{id}", hidden).header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
    }

    private void assertStates(String id, String... states) {
        List<JsonNode> events = dsl.select(OUTBOX_EVENTS.API_OBJECT)
                .from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(id).and(OUTBOX_EVENTS.AGGREGATE_TYPE.eq("payment_intent_state"))
                        .and(OUTBOX_EVENTS.TYPE.eq("payment_intent.changed")))
                .orderBy(OUTBOX_EVENTS.SEQ)
                .fetch(row -> JSON.readTree(row.value1().data()));
        assertEquals(List.of(states), events.stream().map(event -> event.get("state").stringValue()).toList());
        JsonNode current = JSON.readTree(JSON.writeValueAsString(
                intents.canonicalObject(intents.require(merchant.merchantId(), id))));
        assertEquals(current, events.getLast(), "the last event is the payment as it is now");
    }
}
