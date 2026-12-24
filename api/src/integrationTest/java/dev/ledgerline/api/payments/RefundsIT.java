package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.core.CurrencyCode;
import java.util.UUID;
import org.jooq.Record;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Refunds over HTTP: partial and default-full refunds, the cumulative limit (422
 * {@code refund_exceeds_captured}) and the funds guard (422 {@code insufficient_funds}) both before
 * the processor is called, the wrong-state 409, the cross-merchant 404, byte-identical replay, the
 * declined and unknown processor outcomes, and the {@code refund.created} event.
 */
@AutoConfigureMockMvc
class RefundsIT extends RefundTestBase {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private org.jooq.DSLContext dsl;

    @Test
    void partialRefundsAccumulateAndTheDefaultRefundsTheRemainder() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);

        String first = mockMvc.perform(createRefund(merchant, uniqueKey(),
                        "{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":2500,"
                                + "\"reason\":\"requested_by_customer\"}"))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.amount_minor").value(2500))
                .andExpect(jsonPath("$.status").value("succeeded"))
                .andExpect(jsonPath("$.reason").value("requested_by_customer"))
                .andExpect(jsonPath("$.entry_id").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String refundId = JsonPath.read(first, "$.id");

        mockMvc.perform(createRefund(merchant, uniqueKey(),
                        "{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":3000}"))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid());
        assertEquals(5500, intents.require(merchant.merchantId(), intentId).amountRefundedMinor());
        assertEquals("partially_refunded",
                intents.require(merchant.merchantId(), intentId).state().wireName());

        // no amount_minor: the full remaining is refunded and the intent becomes refunded
        mockMvc.perform(createRefund(merchant, uniqueKey(), "{\"payment_intent\":\"" + intentId + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.amount_minor").value(4500));
        assertEquals("refunded", intents.require(merchant.merchantId(), intentId).state().wireName());
        assertEquals(3, dsl.fetchCount(REFUNDS, REFUNDS.PAYMENT_INTENT_ID.eq(intentId)));

        // the refund summary on the intent reflects all three
        mockMvc.perform(get("/v1/payment_intents/{id}", intentId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refunds.total_minor").value(10000))
                .andExpect(jsonPath("$.refunds.count").value(3));

        mockMvc.perform(get("/v1/refunds/{id}", refundId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.id").value(refundId));

        mockMvc.perform(get("/v1/refunds")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("payment_intent", intentId))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data", hasSize(3)));

        mockMvc.perform(get("/v1/refunds")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .param("status", "succeeded"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.data", hasSize(3)));
    }

    @Test
    void replayingARefundIsByteIdenticalAndRefundsOnce() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
        String key = uniqueKey();
        String body = "{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":2500}";

        MvcResult first = mockMvc.perform(createRefund(merchant, key, body))
                .andExpect(status().isCreated())
                .andReturn();
        MvcResult replayed = mockMvc.perform(createRefund(merchant, key, body))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andReturn();

        assertEquals("true", replayed.getResponse().getHeader("Idempotent-Replayed"));
        assertEquals(first.getResponse().getContentAsString(), replayed.getResponse().getContentAsString());
        assertEquals(1, dsl.fetchCount(REFUNDS, REFUNDS.PAYMENT_INTENT_ID.eq(intentId)));
        assertEquals(2500, intents.require(merchant.merchantId(), intentId).amountRefundedMinor());
        String replayedRefundId = JsonPath.read(first.getResponse().getContentAsString(), "$.id");
        assertEquals(1, dsl.fetchCount(PROCESSOR_ATTEMPTS,
                PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("refund")
                        .and(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(replayedRefundId))));
    }

    @Test
    void theLimitAndTheFundsGuardAreCheckedBeforeTheProcessor() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        // no seed: available is 0, so even a small refund fails the funds guard first
        int attemptsBefore = dsl.fetchCount(PROCESSOR_ATTEMPTS, PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("refund"));
        mockMvc.perform(createRefund(merchant, uniqueKey(),
                        "{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":100}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("insufficient_funds"));
        assertEquals(0, intents.require(merchant.merchantId(), intentId).amountRefundedMinor());
        assertEquals(0, dsl.fetchCount(REFUNDS, REFUNDS.PAYMENT_INTENT_ID.eq(intentId)),
                "a rejected refund leaves no row and never reaches the processor");
        assertEquals(attemptsBefore,
                dsl.fetchCount(PROCESSOR_ATTEMPTS, PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("refund")),
                "a rejected refund never reaches the processor");

        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);
        mockMvc.perform(createRefund(merchant, uniqueKey(),
                        "{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":8000}"))
                .andExpect(status().isCreated());
        mockMvc.perform(createRefund(merchant, uniqueKey(),
                        "{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":3000}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("refund_exceeds_captured"));
        assertEquals(8000, intents.require(merchant.merchantId(), intentId).amountRefundedMinor());
    }

    @Test
    void wrongStateAndForeignObjectsAreRejected() throws Exception {
        AuthTestSupport.NewMerchant owner = AuthTestSupport.from(context).newMerchant();
        AuthTestSupport.NewMerchant stranger = AuthTestSupport.from(context).newMerchant();
        String uncaptured = intents.create(owner.merchantId(), 1000, CurrencyCode.CAD, "not captured", null).id();
        seedAvailableFunds(owner, CurrencyCode.CAD, 1_000_000);

        mockMvc.perform(createRefund(owner, uniqueKey(),
                        "{\"payment_intent\":\"" + uncaptured + "\",\"amount_minor\":100}"))
                .andExpect(status().isConflict())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"))
                .andExpect(jsonPath("$.current_state").value("requires_payment_method"));

        String confirmed = confirmedIntent(owner, 1000, CurrencyCode.CAD);
        mockMvc.perform(createRefund(stranger, uniqueKey(),
                        "{\"payment_intent\":\"" + confirmed + "\",\"amount_minor\":100}"))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("not_found"));

        String refundId = JsonPath.read(mockMvc.perform(createRefund(owner, uniqueKey(),
                        "{\"payment_intent\":\"" + confirmed + "\",\"amount_minor\":100}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(get("/v1/refunds/{id}", refundId)
                        .header(HttpHeaders.AUTHORIZATION, stranger.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(ContractValidation.valid());
    }

    @Test
    void aDeclinedRefundIsFailedAndReleasesTheReservation() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);

        Refunds.RefundPreparation preparation = refunds.prepare(merchant.merchantId(), intentId, 2500L,
                "requested_by_customer");
        Refund failed = ledgers.inRetryingTransaction(() -> refunds.finish(preparation,
                new Refunds.RefundCall(new ProcessorClient.RefundOutcome.Declined("do_not_honor"), 1)));

        assertEquals("failed", failed.status());
        assertEquals("do_not_honor", failed.failureCode());
        assertNull(failed.entryId());
        PaymentIntent intent = intents.require(merchant.merchantId(), intentId);
        assertEquals("succeeded", intent.state().wireName(), "a declined refund does not move the intent");
        assertEquals(0, intent.amountRefundedMinor(), "the reservation was released");
        Record attempt = dsl.selectFrom(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(failed.id()))
                .fetchOne();
        assertEquals("declined", attempt.get(PROCESSOR_ATTEMPTS.OUTCOME));
        assertEquals("do_not_honor", attempt.get(PROCESSOR_ATTEMPTS.DECLINE_CODE));

        // the full amount is refundable again
        Refund retry = refunds.create(merchant.merchantId(), intentId, null, "requested_by_customer");
        assertEquals(10_000, retry.amountMinor());
        assertEquals("refunded", intents.require(merchant.merchantId(), intentId).state().wireName());
    }

    @Test
    void anUnknownRefundOutcomeKeepsTheReservationAndEntersTheQueue() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);

        Refunds.RefundPreparation preparation = refunds.prepare(merchant.merchantId(), intentId, 2500L,
                "requested_by_customer");
        Refund pending = ledgers.inRetryingTransaction(() -> refunds.finish(preparation,
                new Refunds.RefundCall(new ProcessorClient.RefundOutcome.Unknown("timeout"), 5)));

        assertEquals("pending", pending.status(), "an unknown outcome is not a decline");
        assertNull(pending.entryId());
        assertEquals(2500, intents.require(merchant.merchantId(), intentId).amountRefundedMinor(),
                "the reservation is kept: the refund may exist at the rail");
        Record attempt = dsl.selectFrom(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(pending.id()))
                .fetchOne();
        assertEquals("unknown", attempt.get(PROCESSOR_ATTEMPTS.OUTCOME));
        assertNotNull(attempt.get(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT));
    }

    @Test
    void aSuccessfulRefundPublishesRefundCreatedAndRefundSucceeded() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String intentId = confirmedIntent(merchant, 10_000, CurrencyCode.CAD);
        seedAvailableFunds(merchant, CurrencyCode.CAD, 1_000_000);

        String refundId = JsonPath.read(mockMvc.perform(createRefund(merchant, uniqueKey(),
                        "{\"payment_intent\":\"" + intentId + "\",\"amount_minor\":2500}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");

        Record created = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.TYPE.eq("refund.created").and(OUTBOX_EVENTS.AGGREGATE_ID.eq(refundId)))
                .fetchOne();
        assertNotNull(created, "a refund publishes refund.created with its row in the first transaction");
        String createdObject = created.get(OUTBOX_EVENTS.API_OBJECT).data();
        assertEquals("pending", JsonPath.read(createdObject, "$.status"));
        assertEquals(2500, (int) JsonPath.read(createdObject, "$.amount_minor"));
        assertEquals(intentId, JsonPath.read(createdObject, "$.payment_intent"));
        assertFalse(createdObject.contains("\"entry_id\""), "the pending refund has no entry yet");

        Record succeeded = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.TYPE.eq("refund.succeeded").and(OUTBOX_EVENTS.AGGREGATE_ID.eq(refundId)))
                .fetchOne();
        assertNotNull(succeeded, "an approved refund publishes refund.succeeded in the final transaction");
        String succeededObject = succeeded.get(OUTBOX_EVENTS.API_OBJECT).data();
        assertEquals("succeeded", JsonPath.read(succeededObject, "$.status"));
        assertEquals(2500, (int) JsonPath.read(succeededObject, "$.amount_minor"));
        assertTrue(succeededObject.contains("\"entry_id\""));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder createRefund(
            AuthTestSupport.NewMerchant merchant, String key, String content) {
        return post("/v1/refunds")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(content);
    }

    private static String uniqueKey() {
        return "ik-" + UUID.randomUUID();
    }
}
