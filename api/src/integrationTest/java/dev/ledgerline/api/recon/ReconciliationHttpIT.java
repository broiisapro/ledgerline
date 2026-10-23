package dev.ledgerline.api.recon;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.CurrencyCode;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.LocalDate;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The reconciliation HTTP surface of FR-1.24: create (idempotent per date, contract-validated),
 * list, read one, list breaks filtered by type, download breaks as RFC 4180 CSV, the 422 for a
 * future date, the 404 for an unknown run, the {@code ledgerline.recon.breaks{type}} metric and the
 * {@code reconciliation.completed} outbox event.
 */
@AutoConfigureMockMvc
@Import(ReconTestConfiguration.class)
class ReconciliationHttpIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final LocalDate CLEAN_DATE = LocalDate.of(2026, 10, 1);
    private static final LocalDate REPLAY_DATE = LocalDate.of(2026, 10, 2);
    private static final LocalDate BREAKS_DATE = LocalDate.of(2026, 10, 3);
    private static final LocalDate FUTURE_DATE = LocalDate.of(2026, 11, 1);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ReconciliationService service;

    @Autowired
    private ReconTestProcessorClient processor;

    @Autowired
    private ReconTestClock clock;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private MeterRegistry metrics;

    private ReconciliationFixtures fixtures;

    @BeforeEach
    void resetFixtures() {
        fixtures = ReconciliationFixtures.from(context);
        processor.clearScriptedSettlement();
        processor.faults(dev.ledgerline.sim.FaultInjection.clean(20261017));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
    }

    @Test
    void createListGetAndCsvAreContractValidated() throws Exception {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = CLEAN_DATE.atTime(10, 0).toInstant(java.time.ZoneOffset.UTC);
        clock.set(now);
        fixtures.charge(merchant, 10000, CAD, 320, now);
        clock.set(ReconTestConfiguration.DEFAULT_NOW);

        MvcResult created = mockMvc.perform(postRuns(merchant, CLEAN_DATE, "ik_recon_clean"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.settlement_date").value("2026-10-01"))
                .andExpect(jsonPath("$.status").value("completed"))
                .andExpect(jsonPath("$.matched_count").value(1))
                .andExpect(jsonPath("$.breaks_count").value(0))
                .andExpect(jsonPath("$.breaks_by_type.missing_in_ledger").value(0))
                .andExpect(jsonPath("$.breaks_by_type.missing_in_settlement").value(0))
                .andExpect(jsonPath("$.breaks_by_type.duplicate").value(0))
                .andExpect(jsonPath("$.breaks_by_type.amount_mismatch").value(0))
                .andExpect(jsonPath("$.breaks_by_type.total").value(0))
                .andExpect(ContractValidation.valid())
                .andReturn();
        String runId = com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(get("/v1/reconciliation/runs").param("limit", "100")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", org.hamcrest.Matchers.hasItem(runId)))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/reconciliation/runs/" + runId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(runId))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/reconciliation/runs/" + runId + "/breaks")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0))
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/reconciliation/runs/" + runId + "/breaks.csv")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.parseMediaType("text/csv")))
                .andExpect(content().string(containsString("break_type,settlement_date,record_type,processor_ref,"
                        + "idempotency_key,ledgerline_object_id,currency,gross_minor,processor_fee_minor,"
                        + "net_minor,occurred_at")))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void replayingThePostIsByteIdenticalAndAPostWithAnotherKeyReusesTheRun() throws Exception {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = REPLAY_DATE.atTime(10, 0).toInstant(java.time.ZoneOffset.UTC);
        clock.set(now);
        fixtures.charge(merchant, 5000, CAD, 175, now);
        clock.set(ReconTestConfiguration.DEFAULT_NOW);

        MvcResult first = mockMvc.perform(postRuns(merchant, REPLAY_DATE, "ik_recon_replay"))
                .andExpect(status().isCreated())
                .andReturn();
        String firstBody = first.getResponse().getContentAsString();
        String runId = com.jayway.jsonpath.JsonPath.read(firstBody, "$.id");

        mockMvc.perform(postRuns(merchant, REPLAY_DATE, "ik_recon_replay"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(content().string(firstBody));

        MvcResult secondKey = mockMvc.perform(postRuns(merchant, REPLAY_DATE, "ik_recon_second_key"))
                .andExpect(status().isCreated())
                .andReturn();
        assertEquals(runId, com.jayway.jsonpath.JsonPath.read(secondKey.getResponse().getContentAsString(), "$.id"),
                "a second key for the same date reuses the stored run");
        assertEquals(1, dsl.fetch("SELECT count(*) FROM recon_runs WHERE settlement_date = ?", REPLAY_DATE)
                .getFirst().get(0, Integer.class));
        assertEquals(1, dsl.fetch("SELECT count(*) FROM settlement_records WHERE run_id = ?", runId)
                .getFirst().get(0, Integer.class), "the replay imports nothing twice");
    }

    @Test
    void aFutureSettlementDateIs422ProblemJson() throws Exception {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();

        mockMvc.perform(postRuns(merchant, FUTURE_DATE, "ik_recon_future"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(jsonPath("$.detail", containsString("is after the current business date")))
                .andExpect(jsonPath("$.request_id").exists());
    }

    @Test
    void breaksAreFilterableAndExportedWithTheMetricAndTheEvent() throws Exception {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();
        Instant now = BREAKS_DATE.atTime(10, 0).toInstant(java.time.ZoneOffset.UTC);
        clock.set(now);
        ReconciliationFixtures.Charge charge = fixtures.charge(merchant, 10000, CAD, 320, now);
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        processor.scriptSettlement(ReconciliationFixtures.file(BREAKS_DATE,
                ReconciliationFixtures.record("CHARGE", charge.processorRef(), charge.processorKey(),
                        charge.paymentIntentId(), CAD, 10000, 30, now),
                ReconciliationFixtures.record("CHARGE", "ch_never_seen", "pi_never_seen:attempt_1",
                        "pi_never_seen", CAD, 4500, 30, now)));
        double before = metrics.counter("ledgerline.recon.breaks", "type", "MISSING_IN_LEDGER").count();

        MvcResult created = mockMvc.perform(postRuns(merchant, BREAKS_DATE, "ik_recon_breaks"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.matched_count").value(1))
                .andExpect(jsonPath("$.breaks_by_type.missing_in_ledger").value(1))
                .andExpect(jsonPath("$.breaks_by_type.total").value(1))
                .andReturn();
        String runId = com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(get("/v1/reconciliation/runs/" + runId + "/breaks")
                        .param("type", "MISSING_IN_LEDGER")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].type").value("MISSING_IN_LEDGER"))
                .andExpect(jsonPath("$.data[0].record_type").value("CHARGE"))
                .andExpect(jsonPath("$.data[0].processor_ref").value("ch_never_seen"))
                .andExpect(jsonPath("$.data[0].idempotency_key").value("pi_never_seen:attempt_1"))
                .andExpect(jsonPath("$.data[0].ledgerline_object_id").value("pi_never_seen"))
                .andExpect(jsonPath("$.data[0].currency").value("CAD"))
                .andExpect(jsonPath("$.data[0].settlement_gross_minor").value(4500))
                .andExpect(jsonPath("$.data[0].ledger_gross_minor").doesNotExist())
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/reconciliation/runs/" + runId + "/breaks")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].detail", containsString("the ledger never saw")));

        mockMvc.perform(get("/v1/reconciliation/runs/" + runId + "/breaks")
                        .param("type", "NOT_A_TYPE")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));

        mockMvc.perform(get("/v1/reconciliation/runs/" + runId + "/breaks.csv")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(
                        "MISSING_IN_LEDGER,2026-10-03,CHARGE,ch_never_seen,pi_never_seen:attempt_1,"
                                + "pi_never_seen,CAD,4500,30,4470,2026-10-03T10:00:00Z")));

        assertEquals(before + 1.0,
                metrics.counter("ledgerline.recon.breaks", "type", "MISSING_IN_LEDGER").count(), 0.0001,
                "the metric counts the classified break");
        assertEquals(1, dsl.fetch("SELECT count(*) FROM outbox_events WHERE type = 'reconciliation.completed' "
                        + "AND aggregate_id = ? AND merchant_id = ?", runId, merchant.merchantId().value())
                .getFirst().get(0, Integer.class), "the run publishes reconciliation.completed");
    }

    @Test
    void anUnknownRunIs404AndAnUnknownBreakTypeIs400() throws Exception {
        AuthTestSupport.NewMerchant merchant = fixtures.merchant();

        mockMvc.perform(get("/v1/reconciliation/runs/rr_00000000000000000000000000")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(ContractValidation.valid());
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder postRuns(
            AuthTestSupport.NewMerchant merchant, LocalDate date, String idempotencyKey) {
        return post("/v1/reconciliation/runs")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"settlement_date\":\"" + date + "\"}");
    }
}
