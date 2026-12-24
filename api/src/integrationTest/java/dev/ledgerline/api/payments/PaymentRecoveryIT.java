package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_TRANSITIONS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.LedgerlineApplication;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.idempotency.MutableClock;
import dev.ledgerline.api.processor.EmbeddedProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.SimulationConfig;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Payment recovery and the classic double-charge test: an unknown outcome is resolved by lookup, never by
 * charging again, and a process that dies between the processor call and tx2 is recovered by a
 * <em>fresh application context</em> on the same database and the same simulator state.
 *
 * <p>The restart is real: the second context is built with {@link SpringApplicationBuilder} against
 * the same Testcontainers database and a shared {@link SimulatedProcessorEngine} instance, so the
 * charge the first context recorded is exactly what the second context's worker looks up. The
 * settlement file is the oracle for "exactly one charge at the processor": it lists one CHARGE row
 * per charge the rail ever recorded.
 */
@AutoConfigureMockMvc
@Import(PaymentRecoveryIT.SharedProcessorConfiguration.class)
class PaymentRecoveryIT extends PostgresIT {

    /** The one clock both contexts and the simulator share. */
    static final MutableClock CLOCK = new MutableClock(Instant.parse("2026-10-17T12:00:00Z"), ZoneOffset.UTC);

    /** The one simulator instance both contexts share: the "same processor state" across the restart. */
    static final SimulatedProcessorEngine ENGINE = SimulatedProcessorEngine.withBundledTestCards(
            SimulationConfig.defaults(20261017L), CLOCK);

    /** {@code @Primary} wins over the application's own clock and processor client. */
    @TestConfiguration(proxyBeanMethods = false)
    static class SharedProcessorConfiguration {

        @Bean
        @Primary
        Clock sharedClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        ProcessorClient sharedProcessorClient() {
            return new EmbeddedProcessorClient(ENGINE);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Environment environment;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private PaymentIntents intents;

    @Autowired
    private PaymentConfirmations confirmations;

    @Test
    void anUnknownOutcomeIsResolvedFromTheProcessorAnswerAndChargesOnce() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = intents.create(merchant.merchantId(), 10000, CurrencyCode.CAD, "timeout then recovery",
                Map.of()).id();

        mockMvc.perform(post("/v1/payment_intents/" + id + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", uniqueKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"pm_test_timeout\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("processing"));

        assertTrue(ENGINE.chargeByIdempotencyKey(id + ":attempt_1").isPresent(),
                "the rail recorded the charge even though the first response timed out");

        CLOCK.advance(Duration.ofSeconds(2));
        try (ConfigurableApplicationContext restarted = restart()) {
            assertEquals(1, restarted.getBean(PaymentRecovery.class).recoverDue(),
                    "the fresh context's worker resolves the due attempt");
        }
        assertResolvedExactlyOnce(merchant, id, "timeout");
    }

    @Test
    void timeoutThenRestartChargesExactlyOnce() {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        String id = intents.create(merchant.merchantId(), 10000, CurrencyCode.CAD, "crash before tx2",
                Map.of()).id();

        // transaction one and the processor call, then the process "dies": no tx2 ever runs
        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant.merchantId(), id,
                new PaymentConfirmations.ConfirmCommand("pm_test_timeout", null, null, null));
        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        assertInstanceOf(ProcessorClient.ChargeOutcome.Unknown.class, call.outcome());
        assertEquals("pending", attemptRow(id).get(PROCESSOR_ATTEMPTS.OUTCOME),
                "without tx2 the attempt is still pending");
        assertNull(attemptRow(id).get(PROCESSOR_ATTEMPTS.COMPLETED_AT));
        assertEquals("processing", dsl.select(PAYMENT_INTENTS.STATUS).from(PAYMENT_INTENTS)
                .where(PAYMENT_INTENTS.ID.eq(id)).fetchOne(PAYMENT_INTENTS.STATUS));

        CLOCK.advance(PaymentRecovery.PENDING_GRACE.plusSeconds(1));
        try (ConfigurableApplicationContext restarted = restart()) {
                assertEquals(1, restarted.getBean(PaymentRecovery.class).recoverDue(),
                    "the restarted worker claims the stale pending attempt");
        }
        // no tx2 ever recorded the delivery marker, so after recovery the error class is unknown
        assertResolvedExactlyOnce(merchant, id, null);
    }

    /**
     * A genuinely fresh context: same datasource, same shared engine, its own bean graph. The
     * datasource and worker settings travel as command-line arguments because they must override
     * {@code application.yaml}, while {@code SpringApplicationBuilder.properties} sets only
     * defaults.
     */
    private ConfigurableApplicationContext restart() {
        return new SpringApplicationBuilder(LedgerlineApplication.class, SharedProcessorConfiguration.class)
                .web(WebApplicationType.SERVLET)
                .run(
                        "--server.port=0",
                        "--spring.datasource.url=" + required("spring.datasource.url"),
                        "--spring.datasource.username=" + required("spring.datasource.username"),
                        "--spring.datasource.password=" + required("spring.datasource.password"),
                        "--spring.flyway.url=" + required("spring.flyway.url"),
                        "--spring.flyway.user=" + required("spring.flyway.user"),
                        "--spring.flyway.password=" + required("spring.flyway.password"),
                        "--ledgerline.outbox.relay.enabled=false",
                        "--ledgerline.webhooks.dispatcher.enabled=false",
                        "--ledgerline.payments.recovery.enabled=false");
    }

    private String required(String key) {
        return java.util.Objects.requireNonNull(environment.getProperty(key), key);
    }

    private void assertResolvedExactlyOnce(AuthTestSupport.NewMerchant merchant, String id,
            String expectedErrorClass) {
        Record intent = dsl.selectFrom(PAYMENT_INTENTS).where(PAYMENT_INTENTS.ID.eq(id)).fetchOne();
        assertNotNull(intent);
        assertEquals("succeeded", intent.get(PAYMENT_INTENTS.STATUS));
        assertEquals("approved", intent.get(PAYMENT_INTENTS.PROCESSOR_OUTCOME));
        assertNotNull(intent.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID));
        assertEquals(320L, intent.get(PAYMENT_INTENTS.FEE_MINOR));

        assertEquals(1, dsl.fetchCount(JOURNAL_ENTRIES,
                org.jooq.impl.DSL.field("{0}->>'payment_intent_id'", String.class, JOURNAL_ENTRIES.METADATA)
                        .eq(id)
                        .and(JOURNAL_ENTRIES.TYPE.eq("PAYMENT_CAPTURE"))),
                "exactly one capture entry in the ledger");

        assertEquals(1, chargeRowsInSettlement(id), "exactly one charge at the processor");
        assertEquals(1, dsl.fetchCount(PROCESSOR_ATTEMPTS, PROCESSOR_ATTEMPTS.OBJECT_ID.eq(id)),
                "no second attempt with a new key");

        assertEquals(1, dsl.fetchCount(OUTBOX_EVENTS,
                OUTBOX_EVENTS.AGGREGATE_ID.eq(id).and(OUTBOX_EVENTS.TYPE.eq("payment_intent.succeeded"))));
        assertEquals(2, dsl.fetchCount(PAYMENT_INTENT_TRANSITIONS,
                PAYMENT_INTENT_TRANSITIONS.PAYMENT_INTENT_ID.eq(id)),
                "confirm and succeed, each recorded once");
        Record attempt = attemptRow(id);
        assertEquals("approved", attempt.get(PROCESSOR_ATTEMPTS.OUTCOME));
        assertEquals(expectedErrorClass, attempt.get(PROCESSOR_ATTEMPTS.ERROR_CLASS),
                "the delivery marker survives recovery when tx2 recorded it, and is absent otherwise");
        assertEquals(1, attempt.get(PROCESSOR_ATTEMPTS.LOOKUP_ATTEMPTS));
        assertNotNull(attempt.get(PROCESSOR_ATTEMPTS.COMPLETED_AT));
        assertEquals(merchant.merchantId().value(), intent.get(PAYMENT_INTENTS.MERCHANT_ID));
    }

    /** The settlement CSV lists one CHARGE row per charge; count the ones for this intent. */
    private long chargeRowsInSettlement(String intentId) {
        String csv = ENGINE.settlementCsv(LocalDate.ofInstant(CLOCK.instant(), ZoneOffset.UTC));
        return csv.lines()
                .filter(line -> line.contains(",CHARGE,") && line.contains(intentId))
                .count();
    }

    private Record attemptRow(String intentId) {
        Record row = dsl.selectFrom(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(intentId).and(PROCESSOR_ATTEMPTS.KIND.eq("charge")))
                .fetchOne();
        assertNotNull(row, "charge attempt for " + intentId);
        return row;
    }

    private static String uniqueKey() {
        return "ik-" + UUID.randomUUID();
    }
}
