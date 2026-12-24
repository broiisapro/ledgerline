package dev.ledgerline.api.payments;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_TRANSITIONS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.LedgerlineApplication;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.processor.EmbeddedProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.SimClock;
import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.SimulationConfig;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The permanent K45 regression: the demo clock's offset and instant are persisted, so a fresh
 * application context on the same database restores the same business time and a
 * {@code processor_attempts} row that ran into a processor timeout becomes due again instead of
 * sitting a month in the future. Without the stored clock offset this test fails: the restarted
 * clock falls back to wall time, {@code PaymentRecovery.recoverDue()} finds nothing, and the intent stays
 * {@code processing}.
 *
 * <p>The restart is real: the second context is built with {@link SpringApplicationBuilder} against
 * the same Testcontainers database, with its own bean graph, its own {@code SimClock} and its own
 * recovery worker. The simulator engine is shared across the two contexts (the rail did not
 * restart), as when the api process is killed and the simulator keeps running.
 */
@AutoConfigureMockMvc
@Import(PaymentRecoveryAfterRestartIT.SharedProcessorConfiguration.class)
class PaymentRecoveryAfterRestartIT extends PostgresIT {

    /** The engine's clock is fixed; the demo clock under test is the api's, not the rail's. */
    private static final SimClock ENGINE_CLOCK = SimClock.at(Instant.parse("2026-10-17T12:00:00Z"));

    /** The rail's state survives the api restart, so the charge recorded before it is still there. */
    private static final SimulatedProcessorEngine ENGINE = SimulatedProcessorEngine.withBundledTestCards(
            SimulationConfig.defaults(20261017L), ENGINE_CLOCK);

    private static final long THIRTY_DAYS_SECONDS = Duration.ofDays(30).toSeconds();

    @DynamicPropertySource
    static void demoMode(DynamicPropertyRegistry registry) {
        registry.add("ledgerline.sim.enabled", () -> true);
        // keep this extra application context cheap on the shared Testcontainers database
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 2);
    }

    /** {@code @Primary} wins over the application's own processor client; the clock stays the app's. */
    @TestConfiguration(proxyBeanMethods = false)
    static class SharedProcessorConfiguration {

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
    private JdbcTemplate jdbc;

    @Autowired
    private PaymentIntents intents;

    @Autowired
    private Clock clock;

    @AfterEach
    void resetPersistedClock() {
        dsl.update(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK)
                .set(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK.SIMULATED_AT,
                        OffsetDateTime.now(ZoneOffset.UTC))
                .set(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK.OFFSET_MICROS, 0L)
                .execute();
    }

    @Test
    void aRestartOnTheAdvancedDemoClockRecoversTheDueAttempt() throws Exception {
        AuthTestSupport auth = AuthTestSupport.from(context);
        AuthTestSupport.NewMerchant merchant = auth.newMerchant();
        AuthTestSupport.LoggedIn session = auth.login(mockMvc, merchant);
        String id = intents.create(merchant.merchantId(), 10000, CurrencyCode.CAD, "restart recovery",
                Map.of()).id();

        // the seed's shape: business time is a month ahead before the payment happens
        Instant beforeAdvance = clock.instant();
        Instant advanced = advance(session, THIRTY_DAYS_SECONDS);
        assertFalse(advanced.isBefore(beforeAdvance.plus(Duration.ofDays(30))),
                "the demo clock is at least thirty days ahead of where it started");

        mockMvc.perform(post("/v1/payment_intents/" + id + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik_" + java.util.UUID.randomUUID().toString().replace("-", ""))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"pm_test_timeout\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("processing"));
        assertTrue(ENGINE.chargeByIdempotencyKey(id + ":attempt_1").isPresent(),
                "the rail recorded the charge even though the response timed out");

        // move past the attempt's first one-second lookup delay, and persist that state
        advance(session, 2);

        Record attempt = attemptRow(id);
        Instant dueAt = attempt.get(PROCESSOR_ATTEMPTS.NEXT_LOOKUP_AT).toInstant();
        assertFalse(dueAt.isAfter(clock.instant()), "the attempt is due before the restart");
        Instant persisted = persistedClock();
        assertFalse(persisted.isAfter(clock.instant()), "the floor is the last advance's own instant");
        assertTrue(persisted.isAfter(clock.instant().minus(Duration.ofSeconds(1))),
                "the floor keeps the advance to the database's microsecond");
        Instant beforeRestart = clock.instant();

        try (ConfigurableApplicationContext restarted = restart()) {
            Clock restored = restarted.getBean(Clock.class);
            assertFalse(restored.instant().isBefore(persisted),
                    "a restarted context never restores earlier than the persisted instant");
            assertFalse(restored.instant().isBefore(beforeRestart),
                    "a restart never moves the demo clock backwards, even by the time it was down");
            assertFalse(restored.instant().isBefore(advanced.minus(Duration.ofSeconds(1))),
                    "the restored clock is at or after the instant the demo advanced to");
            assertEquals(1, restarted.getBean(PaymentRecovery.class).recoverDue(),
                    "the fresh context's worker resolves the attempt that was due before the restart");
        }

        assertResolvedExactlyOnce(merchant, id);
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());
    }

    /** Advances the demo clock through the console and returns the answer's instant. */
    private Instant advance(AuthTestSupport.LoggedIn session, long seconds) throws Exception {
        String body = mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":" + seconds + "}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return Instant.parse(tools.jackson.databind.json.JsonMapper.builder().build()
                .readTree(body).get("now").asString());
    }

    private Instant persistedClock() {
        OffsetDateTime stored = dsl
                .select(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK.SIMULATED_AT)
                .from(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK)
                .fetchOne(dev.ledgerline.db.jooq.Tables.DEMO_CLOCK.SIMULATED_AT);
        assertNotNull(stored, "an advance must persist the demo clock state for the restart to restore");
        return stored.toInstant();
    }

    /**
     * A genuinely fresh context: same datasource, same shared rail, its own bean graph and clock.
     * Command-line arguments override {@code application.yaml}; the builder's properties only set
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
                        "--ledgerline.sim.enabled=true",
                        "--spring.datasource.hikari.maximum-pool-size=2",
                        "--ledgerline.outbox.relay.enabled=false",
                        "--ledgerline.webhooks.dispatcher.enabled=false",
                        "--ledgerline.payments.recovery.enabled=false",
                        "--ledgerline.recon.scheduler.enabled=false",
                        "--ledgerline.payouts.scheduler.enabled=false");
    }

    private String required(String key) {
        return java.util.Objects.requireNonNull(environment.getProperty(key), key);
    }

    private void assertResolvedExactlyOnce(AuthTestSupport.NewMerchant merchant, String id) {
        Record intent = dsl.selectFrom(PAYMENT_INTENTS).where(PAYMENT_INTENTS.ID.eq(id)).fetchOne();
        assertNotNull(intent);
        assertEquals("succeeded", intent.get(PAYMENT_INTENTS.STATUS));
        assertEquals("approved", intent.get(PAYMENT_INTENTS.PROCESSOR_OUTCOME));
        assertNotNull(intent.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID));
        assertEquals(merchant.merchantId().value(), intent.get(PAYMENT_INTENTS.MERCHANT_ID));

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
        assertEquals("timeout", attempt.get(PROCESSOR_ATTEMPTS.ERROR_CLASS),
                "the first delivery timed out and the marker survives recovery");
        assertEquals(1, attempt.get(PROCESSOR_ATTEMPTS.LOOKUP_ATTEMPTS));
        assertNotNull(attempt.get(PROCESSOR_ATTEMPTS.COMPLETED_AT));
    }

    /** The settlement CSV lists one CHARGE row per charge; count the ones for this intent. */
    private long chargeRowsInSettlement(String intentId) {
        String csv = ENGINE.settlementCsv(LocalDate.ofInstant(ENGINE_CLOCK.instant(), ZoneOffset.UTC));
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
}
