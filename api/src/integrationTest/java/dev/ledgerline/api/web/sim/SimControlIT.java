package dev.ledgerline.api.web.sim;

import static dev.ledgerline.api.support.AuthTestSupport.withSession;
import static dev.ledgerline.db.jooq.Tables.DEMO_CLOCK;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.Hold;
import dev.ledgerline.api.ledger.HoldState;
import dev.ledgerline.api.ledger.LedgerHolds;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.processor.EmbeddedProcessorEngine;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.sim.SimClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The demo-mode simulator controls (FR-1.29, decisions K14/K25): the contract-validated
 * {@code /sim-control/*} surface, the shared simulated clock that workers and the embedded
 * processor engine observe, the fault round-trip that actually reaches the engine the processor
 * client uses, and the session-only security with CSRF.
 */
@AutoConfigureMockMvc
class SimControlIT extends PostgresIT {

    @DynamicPropertySource
    static void demoMode(DynamicPropertyRegistry registry) {
        registry.add("ledgerline.sim.enabled", () -> true);
        // keep this extra application context cheap on the shared Testcontainers database
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 2);
    }

    private static final String CLEAN_FAULTS = """
            {"decline_rate":0,"timeout_rate":0,"error_rate":0,"latency_p50_ms":0,"latency_p99_ms":0,
             "settlement_drop_rate":0,"settlement_duplicate_rate":0,"settlement_amount_skew_minor":0,
             "payout_failure_rate":0,"seed":20261017}
            """;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Clock clock;

    @Autowired
    private ProcessorClient processorClient;

    @Autowired
    private EmbeddedProcessorEngine embedded;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerHolds holds;

    @Autowired
    private DSLContext dsl;

    private AuthTestSupport auth;
    private AuthTestSupport.NewMerchant merchant;
    private AuthTestSupport.LoggedIn session;

    @BeforeEach
    void signIn() throws Exception {
        auth = AuthTestSupport.from(context);
        merchant = auth.newMerchant();
        session = auth.login(mockMvc, merchant);
    }

    @AfterEach
    void restoreCleanFaults() throws Exception {
        if (session != null) {
            mockMvc.perform(withSession(put("/sim-control/faults"), session)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CLEAN_FAULTS))
                    .andExpect(status().isOk());
        }
        // the persisted demo-clock floor is shared by every demo context in this database; leave it
        // at wall time so a later test class does not start a month in the future
        resetPersistedClock();
    }

    @Test
    void readingTheClockReturnsTheCurrentInstantWithoutMovingIt() throws Exception {
        Instant before = clock.instant();

        MvcResult result = mockMvc.perform(withSession(get("/sim-control/clock"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.demo_mode").value(true))
                .andExpect(jsonPath("$.advanced_seconds").doesNotExist())
                .andExpect(ContractValidation.valid())
                .andReturn();

        Instant answered = Instant.parse(
                tools.jackson.databind.json.JsonMapper.builder().build()
                        .readTree(result.getResponse().getContentAsString()).get("now").asString());
        assertTrue(!answered.isBefore(before), "the read answers the clock, not an earlier value");
        assertTrue(!answered.isAfter(clock.instant()), "reading the clock must not move it");
    }

    @Test
    void theClockReadAcceptsAMerchantApiKeyAndTheOtherControlsDoNot() throws Exception {
        mockMvc.perform(get("/sim-control/clock")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.demo_mode").value(true))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/sim-control/faults")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
    }

    @Test
    void advancingPersistsTheInstantARestartRestoresFrom() throws Exception {
        MvcResult result = mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":86400}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.advanced_seconds").value(86400))
                .andReturn();

        Instant answered = Instant.parse(
                tools.jackson.databind.json.JsonMapper.builder().build()
                        .readTree(result.getResponse().getContentAsString()).get("now").asString());
        Instant persisted = dsl.select(DEMO_CLOCK.SIMULATED_AT).from(DEMO_CLOCK)
                .fetchOne(DEMO_CLOCK.SIMULATED_AT).toInstant();

        assertTrue(!persisted.isAfter(answered), "the stored floor is the advance's own instant");
        assertTrue(!persisted.isBefore(answered.minusSeconds(1)),
                "the stored floor is the advance's own instant, to the database's microsecond");
    }

    @Test
    void demoModeInstallsTheSimulatedClock() {
        assertInstanceOf(SimClock.class, clock);
    }

    @Test
    void advancingTheClockMovesBusinessTimeAndAnswersTheContractShape() throws Exception {
        Instant before = clock.instant();

        mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":86400}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.advanced_seconds").value(86400))
                .andExpect(jsonPath("$.demo_mode").value(true))
                .andExpect(ContractValidation.valid());

        assertTrue(clock.instant().isAfter(before.plus(Duration.ofHours(23))),
                "the advance must move the injected clock itself");
    }

    @Test
    void invalidAdvancesAreRejected() throws Exception {
        mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));

        mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }

    @Test
    void schedulersObserveTheAdvance() throws Exception {
        MerchantId merchantId = merchant.merchantId();
        Account reserve = ledgers.forMerchant(merchantId).createAccount(new NewAccount("reserve",
                AccountType.ASSET, CurrencyCode.CAD, "reserve"));
        Account equity = ledgers.forMerchant(merchantId).createAccount(new NewAccount("demo_equity",
                AccountType.EQUITY, CurrencyCode.CAD, "equity"));
        ledgers.forMerchant(merchantId).post(new EntryRequest(EntryType.OPENING, "fund", List.of(
                new PostingRequest(reserve.id(), 1000, CurrencyCode.CAD, Layer.POSTED),
                new PostingRequest(equity.id(), -1000, CurrencyCode.CAD, Layer.POSTED))));
        Hold hold = holds.place(merchantId, reserve.id(), 400, CurrencyCode.CAD,
                Optional.of(clock.instant().plusSeconds(3600)), "demo hold");
        assertEquals(HoldState.ACTIVE, hold.state());

        mockMvc.perform(withSession(post("/sim-control/clock/advance"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":86400}"))
                .andExpect(status().isOk());

        await().atMost(15, TimeUnit.SECONDS).pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> holds.find(merchantId, hold.id()).orElseThrow().state() == HoldState.EXPIRED);
    }

    @Test
    void faultsRoundTripThroughTheEngineTheProcessorClientUses() throws Exception {
        assertSame(clock, embedded.clock(), "the accessor carries the clock the engine was built with");
        mockMvc.perform(withSession(get("/sim-control/faults"), session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decline_rate").value(0.0))
                .andExpect(jsonPath("$.payout_failure_rate").value(0.0))
                .andExpect(jsonPath("$.seed").value(20261017))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CLEAN_FAULTS.replace("\"decline_rate\":0", "\"decline_rate\":1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decline_rate").value(1.0))
                .andExpect(ContractValidation.valid());

        assertEquals(1.0, embedded.engine().faults().declineProbability(),
                "the console must write the accessor's engine, without reflection");
        ProcessorClient.ChargeOutcome outcome = processorClient.charge(new ProcessorClient.ChargeRequest(
                "pi_simcontrol_1", 500, CurrencyCode.CAD, "pm_test_visa", "fault check", Map.of()),
                "sim_control_test_1");
        assertInstanceOf(ProcessorClient.ChargeOutcome.Declined.class, outcome,
                "decline_rate=1 must make the very engine used by the processor client decline");

        mockMvc.perform(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CLEAN_FAULTS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decline_rate").value(0.0));
    }

    @Test
    void anIncompleteFaultsDocumentIsRejected() throws Exception {
        mockMvc.perform(withSession(put("/sim-control/faults"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decline_rate\":0.1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }

    @Test
    void settlementRunRunsReconciliationAndReportsTheRecordsTheFileHeld() throws Exception {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);

        mockMvc.perform(withSession(post("/sim-control/settlement/run"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlement_date\":\"" + today + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.settlement_date").value(today.toString()))
                // no charges happened on this date, so the settlement file is the header alone
                .andExpect(jsonPath("$.records_written").value(0))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void aFutureSettlementDateIsABadRequest() throws Exception {
        LocalDate tomorrow = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).plusDays(1);

        mockMvc.perform(withSession(post("/sim-control/settlement/run"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlement_date\":\"" + tomorrow + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }

    @Test
    void theControlsAreSessionOnly() throws Exception {
        // no session: a read is 401, a mutation without the token is the CSRF denial
        mockMvc.perform(get("/sim-control/faults"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        mockMvc.perform(post("/sim-control/clock/advance")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":60}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("csrf_token_invalid"));

        // a valid CSRF token without a session is still 401
        mockMvc.perform(post("/sim-control/clock/advance")
                        .cookie(session.csrfCookie())
                        .header("X-CSRF-Token", session.csrfToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":60}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        // a bearer key cannot use the controls either
        mockMvc.perform(get("/sim-control/faults")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));

        // and a session mutation must carry the CSRF header
        mockMvc.perform(post("/sim-control/clock/advance")
                        .session(session.session())
                        .cookie(session.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"duration_seconds\":60}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("csrf_token_invalid"));
    }

    /** Puts the shared demo-clock state back at wall time; the table is demo-only test state. */
    private void resetPersistedClock() {
        dsl.update(DEMO_CLOCK)
                .set(DEMO_CLOCK.SIMULATED_AT, OffsetDateTime.now(ZoneOffset.UTC))
                .set(DEMO_CLOCK.OFFSET_MICROS, 0L)
                .execute();
    }
}
