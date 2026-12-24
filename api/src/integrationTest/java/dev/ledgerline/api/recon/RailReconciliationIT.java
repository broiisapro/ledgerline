package dev.ledgerline.api.recon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.processor.ProcessorClient.SettlementFile;
import dev.ledgerline.api.processor.ProcessorClient.SettlementRecord;
import dev.ledgerline.api.rails.EmbeddedRailEngine;
import dev.ledgerline.api.rails.MoneyRequest;
import dev.ledgerline.api.rails.MoneyRequestRail;
import dev.ledgerline.api.rails.MoneyRequests;
import dev.ledgerline.api.rails.MoneyRequests.NewMoneyRequest;
import dev.ledgerline.api.rails.RailClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.sim.rail.RailEngine;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Reconciling the bank rail's file: what matches is moved from PENDING to POSTED once, and nothing
 * else is booked. Every test has a business date of its own, because the database is shared.
 */
@AutoConfigureMockMvc
@Import(ReconTestConfiguration.class)
class RailReconciliationIT extends PostgresIT {

    private static final long AMOUNT = 2_500;

    @DynamicPropertySource
    static void withoutTheWorker(DynamicPropertyRegistry registry) {
        registry.add("ledgerline.rail.worker.enabled", () -> false);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ReconciliationService service;

    @Autowired
    private MoneyRequests requests;

    @Autowired
    private MoneyRequestRail rail;

    @Autowired
    private RailClient railClient;

    @Autowired
    private EmbeddedRailEngine embeddedRail;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private ReconTestClock clock;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @Test
    void acceptedRequestsArePostedOnTheirOwnUtcDay() {
        LocalDate date = LocalDate.of(2026, 8, 1);
        MoneyRequest first = accepted(Instant.parse("2026-08-01T00:00:00Z"));
        MoneyRequest last = accepted(Instant.parse("2026-08-01T23:59:59.999999Z"));
        MoneyRequest nextDay = accepted(Instant.parse("2026-08-02T00:00:00Z"));
        assertBalances(3 * AMOUNT, 0);

        ReconRun run = run(date);

        assertThat(run.type()).isEqualTo(ReconRunType.RAIL);
        assertThat(run.matchedCount()).isEqualTo(2);
        assertThat(run.breaksCount()).isZero();
        assertBalances(AMOUNT, 2 * AMOUNT);
        assertThat(current(first).postedEntryId()).isPresent();
        assertThat(current(last).postedEntryId()).isPresent();
        assertThat(current(nextDay).postedEntryId()).isEmpty();
        assertThat(postingsOf(current(first).postedEntryId().orElseThrow())).containsExactly(
                "merchant_balance -2500 POSTED", "merchant_balance 2500 PENDING",
                "rail_clearing -2500 PENDING", "rail_clearing 2500 POSTED");
        assertThat(jdbc.queryForObject("select api_object ->> 'run_type' from outbox_events where type = "
                + "'reconciliation.completed' and aggregate_id = ?", String.class, run.id())).isEqualTo("rail");

        assertThat(run(LocalDate.of(2026, 8, 2)).matchedCount()).isOne();
        assertBalances(0, 3 * AMOUNT);
    }

    @Test
    void loadingAFileAgainPostsNothing() {
        LocalDate date = LocalDate.of(2026, 8, 3);
        MoneyRequest request = accepted(Instant.parse("2026-08-03T10:00:00Z"));
        SettlementFile file = railClient.settlement(date);
        ReconRun first = run(date);
        MoneyRequest posted = current(request);

        assertThat(run(date)).isEqualTo(first);
        // the same records sent again in the next day's file
        ReconRun repeated = apply(date.plusDays(1), file.records());

        assertThat(repeated.matchedCount()).isZero();
        assertThat(repeated.breaksByType()).containsEntry(ReconBreakType.DUPLICATE, 1);
        assertThat(repeated.breaksCount()).isOne();
        assertBalances(0, AMOUNT);
        assertThat(current(request)).isEqualTo(posted);
        assertThat(settlementEntries()).isOne();
    }

    @Test
    void twoRunsAtTheSameMomentPostOnce() throws Exception {
        LocalDate date = LocalDate.of(2026, 8, 5);
        accepted(Instant.parse("2026-08-05T10:00:00Z"));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        CyclicBarrier start = new CyclicBarrier(2);

        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            List<Future<ReconRun>> runs = List.of(0, 1).stream().map(ignored -> threads.submit(() -> {
                start.await();
                return service.run(ReconRunType.RAIL, date);
            })).toList();
            assertThat(runs.get(0).get()).isEqualTo(runs.get(1).get());
        }

        assertBalances(0, AMOUNT);
        assertThat(settlementEntries()).isOne();
    }

    @Test
    void aCorruptedFileIsReportedAndOnlyItsGoodRecordsArePosted() {
        LocalDate date = LocalDate.of(2026, 8, 6);
        Instant noon = Instant.parse("2026-08-06T12:00:00Z");
        MoneyRequest good = accepted(noon);
        MoneyRequest tooLittle = accepted(noon);
        MoneyRequest shortPaid = accepted(noon);
        MoneyRequest wrongCurrency = accepted(noon);
        MoneyRequest left = accepted(noon);
        SettlementRecord goodRecord = record(good, "MONEY_REQUEST", CurrencyCode.CAD, AMOUNT, 0);

        ReconRun run = apply(date, List.of(goodRecord, goodRecord,
                record(tooLittle, "MONEY_REQUEST", CurrencyCode.CAD, AMOUNT - 1, 0),
                record(shortPaid, "MONEY_REQUEST", CurrencyCode.CAD, AMOUNT, 30),
                record(wrongCurrency, "MONEY_REQUEST", CurrencyCode.USD, AMOUNT, 0),
                new SettlementRecord("MONEY_REQUEST", "rail_nobody", "mr_nobody:attempt_1", "mr_nobody",
                        merchantId(), CurrencyCode.CAD, AMOUNT, 0, AMOUNT, noon)));

        assertThat(run.matchedCount()).isOne();
        assertThat(run.breaksByType()).isEqualTo(Map.of(ReconBreakType.DUPLICATE, 1,
                ReconBreakType.AMOUNT_MISMATCH, 3, ReconBreakType.MISSING_IN_LEDGER, 1,
                ReconBreakType.MISSING_IN_SETTLEMENT, 1));
        assertThat(jdbc.queryForObject("select ledger_object_id from recon_breaks where run_id = ? and type = "
                + "'MISSING_IN_SETTLEMENT'", String.class, run.id())).isEqualTo(left.id());
        assertBalances(4 * AMOUNT, AMOUNT);
        assertThat(settlementEntries()).isOne();
        for (MoneyRequest broken : List.of(tooLittle, shortPaid, wrongCurrency, left)) {
            assertThat(current(broken).postedEntryId()).isEmpty();
        }
    }

    @Test
    void aRailFileCannotSettleACardPayment() {
        LocalDate date = LocalDate.of(2026, 8, 7);
        Instant noon = Instant.parse("2026-08-07T12:00:00Z");
        clock.set(noon);
        ReconciliationFixtures.Charge charge = ReconciliationFixtures.from(context)
                .charge(merchant, 10_000, CurrencyCode.CAD, 320, noon);

        ReconRun run = apply(date, List.of(new SettlementRecord("CHARGE", charge.processorRef(), null,
                charge.paymentIntentId(), merchantId(), CurrencyCode.CAD, 10_000, 0, 10_000, noon)));

        assertThat(run.breaksByType()).containsEntry(ReconBreakType.MISSING_IN_LEDGER, 1);
        // and the charge isn't the rail's to miss
        assertThat(run.breaksCount()).isOne();
        assertThat(settlementEntries()).isZero();
    }

    @Test
    void aCardRunLeavesMoneyRequestsAlone() {
        LocalDate date = LocalDate.of(2026, 8, 8);
        MoneyRequest request = accepted(Instant.parse("2026-08-08T10:00:00Z"));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);

        ReconRun card = service.run(date);

        assertThat(card.type()).isEqualTo(ReconRunType.CARD);
        assertThat(card.breaksCount()).isZero();
        assertThat(current(request).postedEntryId()).isEmpty();
        assertThat(run(date).id()).isNotEqualTo(card.id());
        assertBalances(0, AMOUNT);
    }

    @Test
    void anAcceptanceNobodyHasHeardOfYetIsAppliedBeforeItIsSettled() {
        LocalDate date = LocalDate.of(2026, 8, 9);
        clock.set(Instant.parse("2026-08-09T10:00:00Z"));
        MoneyRequest request = requested();
        engine().accept(current(request).railRef().orElseThrow());
        assertBalances(0, 0);

        ReconRun run = run(date);

        assertThat(run.matchedCount()).isOne();
        assertThat(run.breaksCount()).isZero();
        assertBalances(0, AMOUNT);
        assertThat(jdbc.queryForList("select type from outbox_events where aggregate_id = ? order by seq",
                String.class, request.id())).containsExactly("money_request.created", "money_request.accepted");
    }

    @Test
    void aRailRunIsAskedForByItsTypeAndSaysSo() throws Exception {
        accepted(Instant.parse("2026-08-10T10:00:00Z"));
        clock.set(ReconTestConfiguration.DEFAULT_NOW);

        create("{\"settlement_date\":\"2026-08-10\",\"run_type\":\"rail\"}", "ik_rail_run")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.run_type").value("rail"))
                .andExpect(jsonPath("$.matched_count").value(1))
                .andExpect(ContractValidation.valid());
        for (String body : List.of("{\"settlement_date\":\"2026-08-10\"}",
                "{\"settlement_date\":\"2026-08-10\",\"run_type\":\"card\"}")) {
            create(body, "ik_card_run_" + body.length())
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.run_type").doesNotExist())
                    .andExpect(jsonPath("$.matched_count").value(0))
                    .andExpect(ContractValidation.valid());
        }
        create("{\"settlement_date\":\"2026-08-10\",\"run_type\":\"wire\"}", "ik_wire_run")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }

    /** A request the payer accepted at this moment, already booked as pending. */
    private MoneyRequest accepted(Instant at) {
        clock.set(at);
        MoneyRequest request = requested();
        engine().accept(current(request).railRef().orElseThrow());
        rail.followUp(List.of(request.id()));
        return current(request);
    }

    private MoneyRequest requested() {
        MoneyRequest request = ledgers.inRetryingTransaction(() -> requests.create(merchant.merchantId(),
                new NewMoneyRequest("payer@example.test", AMOUNT, "CAD", null, clock.instant().plusSeconds(60))));
        rail.send(request);
        return request;
    }

    private MoneyRequest current(MoneyRequest request) {
        return requests.require(merchant.merchantId(), request.id());
    }

    private ReconRun run(LocalDate date) {
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        return service.run(ReconRunType.RAIL, date);
    }

    /** Reconciles a file made of exactly these records. */
    private ReconRun apply(LocalDate date, List<SettlementRecord> records) {
        clock.set(ReconTestConfiguration.DEFAULT_NOW);
        SettlementFile file = new SettlementFile(date, "0".repeat(64), records);
        return ledgers.inRetryingTransaction(() -> service.apply(ReconRunType.RAIL, date, file));
    }

    private static SettlementRecord record(MoneyRequest request, String type, CurrencyCode currency, long gross,
            long fee) {
        return new SettlementRecord(type, request.railRef().orElseThrow(), request.id() + ":attempt_1",
                request.id(), request.merchantId().value(), currency, gross, fee, gross - fee,
                request.resolvedAt().orElseThrow());
    }

    /** Both accounts hold the same: what is on its way and what has settled. */
    private void assertBalances(long onItsWay, long settled) {
        for (String code : List.of("rail_clearing", "merchant_balance")) {
            Balances balances = accounts.findByCode(merchant.merchantId(), code, CurrencyCode.CAD)
                    .map(account -> ledgers.forMerchant(merchant.merchantId()).balances(account.id()))
                    .orElse(new Balances(0, 0, 0, 0, clock.instant()));
            assertThat(balances.posted()).as(code + " posted").isEqualTo(settled);
            assertThat(balances.pending()).as(code + " pending").isEqualTo(onItsWay + settled);
        }
        assertThat(ledgers.forMerchant(merchant.merchantId()).verifyIntegrity().ok()).isTrue();
        ProjectionConsistency.assertMatches(jdbc, new MerchantId(merchantId()));
    }

    private List<String> postingsOf(String entryId) {
        return jdbc.queryForList("select a.code || ' ' || p.amount_minor || ' ' || p.layer from postings p"
                + " join accounts a on a.id = p.account_id where p.entry_id = ? order by 1", String.class, entryId);
    }

    private int settlementEntries() {
        return jdbc.queryForObject("select count(*) from journal_entries where merchant_id = ? and type = "
                + "'SETTLEMENT'", Integer.class, merchantId());
    }

    private ResultActions create(String body, String key) throws Exception {
        return mockMvc.perform(post("/v1/reconciliation/runs")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private RailEngine engine() {
        return embeddedRail.engine().orElseThrow();
    }

    private String merchantId() {
        return merchant.merchantId().value();
    }
}
