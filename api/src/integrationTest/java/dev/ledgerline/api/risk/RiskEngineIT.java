package dev.ledgerline.api.risk;

import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.RISK_DECISIONS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.payments.risk.PaymentContext;
import dev.ledgerline.api.payments.risk.RiskVerdict;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;

/** The risk check with the rules this build ships and nothing set, seen from the public API. */
@AutoConfigureMockMvc
class RiskEngineIT extends PostgresIT {

    /** {@code max_attempts} of the shipped rules. */
    private static final int ALLOWED_ATTEMPTS = 30;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private RiskDecisionStore decisions;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private Clock clock;

    @MockitoSpyBean
    private ProcessorClient processor;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void newMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @Test
    void anOrdinaryPaymentIsChargedAndItsDecisionIsKept() throws Exception {
        String id = createIntent("CA", "CA");

        confirm(id).andExpect(jsonPath("$.state").value("succeeded"));

        assertChargedOnce(id);
        timeline(id)
                .andExpect(jsonPath("$.risk.action").value("ALLOW"))
                .andExpect(jsonPath("$.risk.score").value(0))
                .andExpect(jsonPath("$.risk.reasons.length()").value(5));
    }

    @Test
    void aBurstWithOneCardIsBlockedWithoutAProcessorCall() throws Exception {
        for (int attempt = 1; attempt <= ALLOWED_ATTEMPTS; attempt++) {
            confirm(createIntent("CA", "CA")).andExpect(jsonPath("$.state").value("succeeded"));
        }
        String oneTooMany = createIntent("CA", "CA");

        confirm(oneTooMany)
                .andExpect(jsonPath("$.state").value("failed"))
                .andExpect(jsonPath("$.failure_code").value("risk_blocked"));

        assertNeverCharged(oneTooMany);
        timeline(oneTooMany)
                .andExpect(jsonPath("$.risk.action").value("BLOCK"))
                .andExpect(jsonPath("$.risk.score").value(100))
                .andExpect(jsonPath("$.risk.reasons[0].rule").value("velocity_card_fingerprint"))
                .andExpect(jsonPath("$.risk.reasons[0].fired").value(true))
                .andExpect(jsonPath("$.risk.reasons[0].inputs.attempts").value(ALLOWED_ATTEMPTS + 1))
                .andExpect(jsonPath("$.risk.reasons[0].thresholds.max_attempts").value(ALLOWED_ATTEMPTS))
                .andExpect(jsonPath("$.risk.reasons[1].fired").value(false));
    }

    /**
     * A burst is sent in parallel, so attempts that overlap have to see each other. The first one is
     * stopped after it looked up the card and before its decision is stored; the second may not be
     * judged until that is done.
     */
    @Test
    void anAttemptWaitsForTheOneBeforeItWithTheSameCard() throws Exception {
        CountDownLatch firstHasLooked = new CountDownLatch(1);
        CountDownLatch firstMayGoOn = new CountDownLatch(1);
        RiskHistory stopsTheFirst = new RiskHistory(dsl) {
            @Override
            public RiskFeatures.AmountHistory amounts(MerchantId merchant, String judgedIntentId,
                    CurrencyCode currency, Instant now, Duration window) {
                if (firstHasLooked.getCount() > 0) {
                    firstHasLooked.countDown();
                    await(firstMayGoOn);
                }
                return super.amounts(merchant, judgedIntentId, currency, now, window);
            }
        };
        RiskEngine engine = new RiskEngine(oneAttemptPerMinute(),
                new RiskFeatureReader(stopsTheFirst, decisions), decisions, transactions, ids, clock);
        PaymentContext first = context(createIntent("CA", "CA"));
        PaymentContext second = context(createIntent("CA", "CA"));

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<RiskVerdict> firstVerdict = pool.submit(() -> engine.assess(first));
            await(firstHasLooked);
            Future<RiskVerdict> secondVerdict = pool.submit(() -> engine.assess(second));
            while (!secondVerdict.isDone() && !someoneWaitsForAnAdvisoryLock()) {
                Thread.onSpinWait();
            }
            firstMayGoOn.countDown();

            assertEquals(RiskVerdict.Action.ALLOW, firstVerdict.get().action());
            assertEquals(RiskVerdict.Action.BLOCK, secondVerdict.get().action());
        }
    }

    @Test
    void aCountryMismatchWaitsForAReviewAndAnApprovalChargesOnce() throws Exception {
        String id = createIntent("US", "CA");

        confirm(id)
                .andExpect(jsonPath("$.state").value("processing"))
                .andExpect(jsonPath("$.review_status").value("pending"));

        assertNeverCharged(id);
        timeline(id)
                .andExpect(jsonPath("$.risk.action").value("REVIEW"))
                .andExpect(jsonPath("$.risk.reasons[2].rule").value("country_mismatch"))
                .andExpect(jsonPath("$.risk.reasons[2].fired").value(true))
                .andExpect(jsonPath("$.risk.reasons[2].inputs.card_country").value("US"))
                .andExpect(jsonPath("$.risk.reasons[2].inputs.ip_country").value("CA"));

        send("/v1/payment_intents/" + id + "/review", "{\"decision\": \"approve\"}")
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andExpect(jsonPath("$.state").value("succeeded"));
        send("/v1/payment_intents/" + id + "/review", "{\"decision\": \"approve\"}").andExpect(status().isOk());

        assertChargedOnce(id);
        assertEquals(1, storedDecisions("REVIEW"), "an approval is a person's decision, not a second check");
    }

    private static RiskRules oneAttemptPerMinute() throws Exception {
        String shipped = new ClassPathResource("risk/rules.yaml").getContentAsString(StandardCharsets.UTF_8);
        return RiskRulesLoader.parse(shipped.replace("max_attempts: " + ALLOWED_ATTEMPTS, "max_attempts: 1"));
    }

    private PaymentContext context(String intentId) {
        Instant now = clock.instant();
        return new PaymentContext(merchant.merchantId().value(), intentId, 4200, CurrencyCode.CAD, "pm_test_visa",
                "00112233aabbccdd", "CA", "CA", now, now);
    }

    private boolean someoneWaitsForAnAdvisoryLock() {
        return dsl.fetchCount(DSL.table("pg_locks"), DSL.condition("locktype = 'advisory' and not granted")) > 0;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "the other attempt never got this far");
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    private int storedDecisions(String action) {
        return dsl.fetchCount(RISK_DECISIONS, RISK_DECISIONS.MERCHANT_ID.eq(merchant.merchantId().value())
                .and(RISK_DECISIONS.ACTION.eq(action)));
    }

    private void assertNeverCharged(String id) {
        verify(processor, never()).charge(argThat(charge -> charge.objectId().equals(id)), any());
        assertEquals(0, dsl.fetchCount(PROCESSOR_ATTEMPTS, PROCESSOR_ATTEMPTS.OBJECT_ID.eq(id)));
        assertEquals(0, captureEntries(id));
    }

    private void assertChargedOnce(String id) {
        verify(processor, times(1)).charge(argThat(charge -> charge.objectId().equals(id)), eq(id + ":attempt_1"));
        assertEquals(1, captureEntries(id));
    }

    private int captureEntries(String id) {
        return dsl.fetchCount(JOURNAL_ENTRIES,
                DSL.field("{0}->>'payment_intent_id'", String.class, JOURNAL_ENTRIES.METADATA).eq(id));
    }

    private String createIntent(String cardCountry, String ipCountry) throws Exception {
        String body = send("/v1/payment_intents", """
                {"amount_minor": 4200, "currency": "CAD",
                 "metadata": {"simulated_card_country": "%s", "simulated_ip_country": "%s"}}
                """.formatted(cardCountry, ipCountry))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private ResultActions confirm(String id) throws Exception {
        return send("/v1/payment_intents/" + id + "/confirm", "{\"payment_method\": \"pm_test_visa\"}")
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid());
    }

    private ResultActions send(String path, String content) throws Exception {
        return mockMvc.perform(post(path)
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(content));
    }

    private ResultActions timeline(String id) throws Exception {
        return mockMvc.perform(get("/v1/payment_intents/" + id + "/timeline")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Ledgerline-Version", "2027-02-01"))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid());
    }
}
