package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.payments.risk.PaymentContext;
import dev.ledgerline.api.payments.risk.RiskDecisionView;
import dev.ledgerline.api.payments.risk.RiskDecisions;
import dev.ledgerline.api.payments.risk.RiskGate;
import dev.ledgerline.api.payments.risk.RiskReason;
import dev.ledgerline.api.payments.risk.RiskVerdict;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The risk check in front of a confirmation, with a gate that answers what the test tells it to: a
 * blocked payment and a held one never reach the processor, an approval charges exactly once, and a
 * rejection never charges.
 */
@AutoConfigureMockMvc
@Import(PaymentReviewIT.StubbedRisk.class)
class PaymentReviewIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private PaymentIntents intents;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private StubGate gate;

    @MockitoSpyBean
    private ProcessorClient processor;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void newMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
        gate.seen.clear();
    }

    @Test
    void theGateSeesTheWholePaymentOutsideAnyTransaction() throws Exception {
        gate.answer = RiskVerdict.Action.ALLOW;
        String id = createIntent("""
                {"amount_minor": 4200, "currency": "CAD",
                 "metadata": {"simulated_card_country": "us", "simulated_ip_country": "FR"}}
                """);

        confirm(id, key(), "4242424242424242").andExpect(jsonPath("$.state").value("succeeded"));

        PaymentContext seen = gate.seen.getFirst();
        assertEquals(1, gate.seen.size());
        assertEquals(merchant.merchantId().value(), seen.merchantId());
        assertEquals(id, seen.intentId());
        assertEquals(4200, seen.amountMinor());
        assertEquals(CurrencyCode.CAD, seen.currency());
        assertEquals("pm_test_visa", seen.paymentMethod(), "a card number is replaced by its token");
        assertEquals(PaymentReviews.fingerprint("pm_test_visa"), seen.cardFingerprint());
        assertEquals("US", seen.cardCountry());
        assertEquals("FR", seen.ipCountry());
        assertFalse(seen.merchantCreatedAt().isAfter(Instant.now().plusSeconds(60)));
        assertFalse(gate.calledInTransaction, "the gate stores its decision itself, so no transaction may be open");
    }

    @Test
    void aPaymentThatCannotBeConfirmedIsNotJudged() throws Exception {
        gate.answer = RiskVerdict.Action.ALLOW;
        String id = createIntent();
        confirm(id, key(), "pm_test_visa").andExpect(status().isOk());

        confirm(id, key(), "pm_test_visa").andExpect(status().isConflict());
        confirm(createIntent(), key(), "pm_test_unknown").andExpect(status().isBadRequest());

        assertEquals(1, gate.seen.size());
    }

    @Test
    void aBlockedPaymentFailsWithoutAProcessorCallOrALedgerEntry() throws Exception {
        gate.answer = RiskVerdict.Action.BLOCK;
        String id = createIntent();

        confirm(id, key(), "pm_test_visa")
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("failed"))
                .andExpect(jsonPath("$.failure_code").value("risk_blocked"))
                .andExpect(jsonPath("$.review_status").doesNotExist());

        assertNeverCharged(id);
        assertEquals(List.of("payment_intent.failed"), events(id));
    }

    @Test
    void aHeldPaymentWaitsWithoutAProcessorCall() throws Exception {
        String id = heldPayment("pm_test_visa");

        assertNeverCharged(id);
        assertEquals(List.of(), events(id));
        mockMvc.perform(get("/v1/payment_intents/" + id)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("processing"))
                .andExpect(jsonPath("$.review_status").value("pending"))
                .andExpect(jsonPath("$.payment_method.last4").value("4242"));
    }

    @Test
    void anApprovalChargesExactlyOnceAndARepeatedOneAnswersTheSameBytes() throws Exception {
        String id = heldPayment("pm_test_visa");
        String key = key();

        String first = body(review(id, key, "approve")
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("succeeded"))
                .andExpect(jsonPath("$.review_status").value("approved")));
        String replayed = body(review(id, key, "approve").andExpect(status().isOk()));
        String repeated = body(review(id, key(), "approve").andExpect(status().isOk()));

        assertEquals(first, replayed, "the same request again");
        assertEquals(first, repeated, "the same decision in a new request");
        assertChargedOnce(id);
        assertEquals(List.of("payment_intent.succeeded"), events(id));
    }

    @RepeatedTest(10)
    void approvalsAtTheSameTimeChargeOnce() throws Exception {
        String id = heldPayment("pm_test_visa");

        List<Integer> answers = decideAtTheSameTime(id, Collections.nCopies(8, "approve"));

        assertChargedOnce(id);
        assertEquals(Collections.nCopies(8, 200), answers);
    }

    /** What decides the races above, without the race: someone else approved after this caller looked. */
    @Test
    void aDecisionOnAnOutdatedPaymentIsAConflict() throws Exception {
        String id = heldPayment("pm_test_visa");
        PaymentIntent outdated = intents.require(merchant.merchantId(), id);
        review(id, key(), "approve").andExpect(status().isOk());

        assertThrows(ConcurrencyConflictException.class, () -> transactions.inTransaction(
                () -> intents.recordReview(outdated, ReviewStatus.APPROVED)));
        assertThrows(ConcurrencyConflictException.class, () -> transactions.inTransaction(
                () -> intents.recordRiskFailure(outdated, "risk_rejected", ReviewStatus.REJECTED)));

        assertEquals("approved", intents.require(merchant.merchantId(), id).reviewStatus().wireName());
    }

    @RepeatedTest(10)
    void onlyOneOfTwoOppositeDecisionsWins() throws Exception {
        String id = heldPayment("pm_test_visa");

        List<Integer> answers = decideAtTheSameTime(id, List.of("approve", "reject", "approve", "reject"));

        if (answers.get(0) == 200) {
            assertEquals(List.of(200, 409, 200, 409), answers);
            assertChargedOnce(id);
            assertEquals(List.of("payment_intent.succeeded"), events(id));
        } else {
            assertEquals(List.of(409, 200, 409, 200), answers);
            assertNeverCharged(id);
            assertEquals(List.of("payment_intent.failed"), events(id));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "4000000000000002, failed, card_declined",
            "4000000000009995, failed, insufficient_funds",
            "4000000000000119, processing,",
            "4000000000000259, succeeded,"})
    void anApprovedCardNumberBehavesLikeTheSameCardWithoutAReview(String pan, String state, String failureCode)
            throws Exception {
        String id = heldPayment(pan);

        ResultActions approved = review(id, key(), "approve")
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value(state));

        if (failureCode != null) {
            approved.andExpect(jsonPath("$.failure_code").value(failureCode));
        }
        verify(processor, times(1)).charge(argThat(charge -> charge.objectId().equals(id)), any());
    }

    @Test
    void aRejectionFailsThePaymentWithoutAProcessorCall() throws Exception {
        String id = heldPayment("pm_test_visa");

        String first = body(review(id, key(), "reject")
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("failed"))
                .andExpect(jsonPath("$.failure_code").value("risk_rejected"))
                .andExpect(jsonPath("$.review_status").value("rejected")));
        String repeated = body(review(id, key(), "reject").andExpect(status().isOk()));

        assertEquals(first, repeated);
        assertNeverCharged(id);
        assertEquals(List.of("payment_intent.failed"), events(id));
    }

    @Test
    void theOppositeDecisionAndAPaymentThatWasNeverHeldAreConflicts() throws Exception {
        String rejected = heldPayment("pm_test_visa");
        review(rejected, key(), "reject").andExpect(status().isOk());
        String approved = heldPayment("pm_test_visa");
        review(approved, key(), "approve").andExpect(status().isOk());

        review(rejected, key(), "approve")
                .andExpect(status().isConflict())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.code").value("invalid_state_transition"));
        review(approved, key(), "reject").andExpect(status().isConflict());
        review(createIntent(), key(), "approve").andExpect(status().isConflict());

        assertNeverCharged(rejected);
        assertChargedOnce(approved);
    }

    @Test
    void anotherMerchantsPaymentAndAnUnknownDecisionAreRefused() throws Exception {
        String id = heldPayment("pm_test_visa");

        review(id, key(), "maybe").andExpect(status().isBadRequest());
        merchant = AuthTestSupport.from(context).newMerchant();
        review(id, key(), "approve").andExpect(status().isNotFound());

        assertNeverCharged(id);
    }

    @Test
    void theTimelineShowsTheDecisionInBothApiVersions() throws Exception {
        String id = heldPayment("pm_test_visa");

        timeline(id, "2027-02-01")
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.risk.decision_id").value(StubbedRisk.DECISION_ID))
                .andExpect(jsonPath("$.risk.action").value("REVIEW"))
                .andExpect(jsonPath("$.risk.reasons[0].inputs.card_country").value("CA"))
                .andExpect(jsonPath("$.risk.decided_at").value("2026-11-02T10:00:00Z"));
        timeline(id, "2026-11-01")
                .andExpect(jsonPath("$.risk.decided_at").value(Instant.parse("2026-11-02T10:00:00Z").getEpochSecond()));
        timeline(createIntent(), "2027-02-01")
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.risk").doesNotExist());
    }

    private String heldPayment(String paymentMethod) throws Exception {
        gate.answer = RiskVerdict.Action.REVIEW;
        String id = createIntent();
        confirm(id, key(), paymentMethod)
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("processing"))
                .andExpect(jsonPath("$.review_status").value("pending"));
        return id;
    }

    /** Sends every decision from its own thread, all released together; the statuses in the same order. */
    private List<Integer> decideAtTheSameTime(String id, List<String> decisions) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> answers = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(decisions.size())) {
            for (String decision : decisions) {
                answers.add(pool.submit(() -> {
                    start.await();
                    return review(id, key(), decision).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> answer : answers) {
            statuses.add(answer.get());
        }
        return statuses;
    }

    private void assertNeverCharged(String id) {
        verify(processor, never()).charge(argThat(charge -> charge.objectId().equals(id)), any());
        assertEquals(0, dsl.fetchCount(PROCESSOR_ATTEMPTS, PROCESSOR_ATTEMPTS.OBJECT_ID.eq(id)));
        assertEquals(0, captureEntries(id));
    }

    private void assertChargedOnce(String id) {
        verify(processor, times(1)).charge(argThat(charge -> charge.objectId().equals(id)),
                eq(id + ":attempt_1"));
        assertEquals(1, dsl.fetchCount(PROCESSOR_ATTEMPTS, PROCESSOR_ATTEMPTS.OBJECT_ID.eq(id)));
        assertEquals(1, captureEntries(id));
    }

    private int captureEntries(String id) {
        return dsl.fetchCount(JOURNAL_ENTRIES,
                DSL.field("{0}->>'payment_intent_id'", String.class, JOURNAL_ENTRIES.METADATA).eq(id));
    }

    /** The events merchants can see. */
    private List<String> events(String id) {
        return dsl.select(OUTBOX_EVENTS.TYPE)
                .from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(id).and(OUTBOX_EVENTS.AGGREGATE_TYPE.eq("payment_intent")))
                .orderBy(OUTBOX_EVENTS.SEQ)
                .fetch(OUTBOX_EVENTS.TYPE);
    }

    private String createIntent() throws Exception {
        return createIntent("{\"amount_minor\": 10000, \"currency\": \"CAD\"}");
    }

    private String createIntent(String content) throws Exception {
        return JsonPath.read(body(send("/v1/payment_intents", key(), content).andExpect(status().isCreated())), "$.id");
    }

    private ResultActions confirm(String id, String key, String paymentMethod) throws Exception {
        return send("/v1/payment_intents/" + id + "/confirm", key, """
                {"payment_method": "%s", "card_exp_month": 12, "card_exp_year": 2030, "card_cvc": "123"}
                """.formatted(paymentMethod));
    }

    private ResultActions review(String id, String key, String decision) throws Exception {
        return send("/v1/payment_intents/" + id + "/review", key, "{\"decision\": \"" + decision + "\"}");
    }

    private ResultActions send(String path, String key, String content) throws Exception {
        return mockMvc.perform(post(path)
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(content));
    }

    private ResultActions timeline(String id, String version) throws Exception {
        return mockMvc.perform(get("/v1/payment_intents/" + id + "/timeline")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Ledgerline-Version", version));
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString();
    }

    private static String key() {
        return "ik-" + UUID.randomUUID();
    }

    /** Answers what the test set, and remembers what it was asked. */
    static class StubGate implements RiskGate {

        final List<PaymentContext> seen = new ArrayList<>();
        volatile RiskVerdict.Action answer = RiskVerdict.Action.ALLOW;
        volatile boolean calledInTransaction;

        @Override
        public RiskVerdict assess(PaymentContext context) {
            seen.add(context);
            calledInTransaction |= TransactionSynchronizationManager.isActualTransactionActive();
            return new RiskVerdict(answer, 50, List.of(), StubbedRisk.DECISION_ID);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubbedRisk {

        static final String DECISION_ID = "rd_8c2v5n7m9q1w3x4z6t8r0p2k5h";

        @Bean
        StubGate stubGate() {
            return new StubGate();
        }

        /** A stored decision for every payment that was judged. */
        @Bean
        RiskDecisions stubDecisions(StubGate gate) {
            return (merchantId, intentId) -> gate.seen.stream()
                    .filter(judged -> judged.intentId().equals(intentId))
                    .findFirst()
                    .map(judged -> new RiskDecisionView(DECISION_ID, gate.answer.name(), 50,
                            List.of(new RiskReason("country_mismatch",
                                    Map.of("card_country", judged.cardCountry()), Map.of(), true)),
                            Instant.parse("2026-11-02T10:00:00Z")));
        }
    }
}
