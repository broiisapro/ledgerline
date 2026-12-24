package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.RM_MERCHANT_DAILY_SUMMARY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.PaymentConfirmations;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.payments.Refunds;
import dev.ledgerline.api.payouts.PayoutTestClock;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.streaming.OutboxLog;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@code GET /v1/reports/daily_summary} gives the same bytes with read models on and off, on payments
 * and refunds made by the real flows on a clock that is moved by hand.
 */
@AutoConfigureMockMvc
class DailySummaryIT extends PostgresIT {

    /** Half an hour before midnight, where a wrong time zone shows. */
    private static final Instant START = Instant.parse("2026-10-17T23:30:00Z");
    private static final String OCTOBER = "?from=2026-10-01&to=2026-10-31";

    /** Answers from whichever query a test has chosen. */
    static final class SwitchedQuery implements DailySummaryQuery {

        private DailySummaryQuery current;

        @Override
        public List<DailySummaryRow> rows(MerchantId merchant, LocalDate from, LocalDate to,
                Optional<CurrencyCode> currency) {
            return current.rows(merchant, from, to, currency);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Setup {

        @Bean
        @Primary
        PayoutTestClock testClock() {
            return new PayoutTestClock(START);
        }

        @Bean
        @Primary
        SwitchedQuery switchedQuery() {
            return new SwitchedQuery();
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private DSLContext dsl;
    @Autowired
    private TransactionHelper transactions;
    @Autowired
    private WebhookEnvelopeRenderer envelopes;
    @Autowired
    private PayoutTestClock clock;
    @Autowired
    private SwitchedQuery query;
    @Autowired
    private DailySummaryReadModel readModel;
    @Autowired
    private PaymentIntents intents;
    @Autowired
    private PaymentConfirmations confirmations;
    @Autowired
    private Refunds refunds;
    @Autowired
    private MerchantLedgers ledgers;
    @Autowired
    private LedgerAccounts accounts;

    private OutboxLog log;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void anEmptyReadModel() {
        OutboxLog.rewind(dsl, readModel.consumer());
        dsl.deleteFrom(RM_MERCHANT_DAILY_SUMMARY).execute();
        log = new OutboxLog(dsl, envelopes, transactions, clock);
        merchant = AuthTestSupport.from(context).newMerchant();
        query.current = new SourceDailySummaryQuery(dsl);
    }

    @Test
    void theJsonIsTheSameWithReadModelsOnAndOff() throws Exception {
        fund(CurrencyCode.CAD);
        String first = pay(merchant, 10_000, CurrencyCode.CAD);
        pay(merchant, 2_500, CurrencyCode.CAD);
        pay(merchant, 4_000, CurrencyCode.USD);
        fail(700);
        intents.create(merchant.merchantId(), 900, CurrencyCode.CAD, "never confirmed", Map.of());
        postACaptureByHand();
        log.deliverTo(readModel);
        clock.advance(Duration.ofHours(1));
        refund(first, 3_000, new ProcessorClient.RefundOutcome.Declined("do_not_honor"));
        refunds.create(merchant.merchantId(), first, 1_000L, "requested_by_customer");
        refunds.create(merchant.merchantId(), first, null, "requested_by_customer");
        pay(merchant, 100, CurrencyCode.CAD);
        pay(AuthTestSupport.from(context).newMerchant(), 77_700, CurrencyCode.CAD);
        log.deliverTo(readModel);

        String off = summary(OCTOBER);
        mockMvc.perform(get("/v1/reports/daily_summary" + OCTOBER)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].date").value("2026-10-17"))
                .andExpect(jsonPath("$.data[0].currency").value("CAD"))
                .andExpect(jsonPath("$.data[0].gross_minor").value(12_500))
                .andExpect(jsonPath("$.data[0].refunds_minor").value(0))
                .andExpect(jsonPath("$.data[0].payments_count").value(2))
                .andExpect(jsonPath("$.data[1].date").value("2026-10-17"))
                .andExpect(jsonPath("$.data[1].currency").value("USD"))
                .andExpect(jsonPath("$.data[1].gross_minor").value(4_000))
                .andExpect(jsonPath("$.data[2].date").value("2026-10-18"))
                .andExpect(jsonPath("$.data[2].gross_minor").value(100))
                .andExpect(jsonPath("$.data[2].refunds_minor").value(10_000))
                .andExpect(jsonPath("$.data[2].payments_count").value(1))
                .andExpect(jsonPath("$.data[2].refunds_count").value(2));
        for (String filter : List.of(OCTOBER, OCTOBER + "&currency=USD", "?from=2026-10-18&to=2026-10-18",
                "?from=2026-10-17&to=2026-10-17&currency=CAD", "?from=2026-11-01&to=2026-11-30",
                "?from=0001-01-01&to=9999-12-31")) {
            query.current = new SourceDailySummaryQuery(dsl);
            String expected = summary(filter);
            query.current = new ReadModelDailySummaryQuery(dsl);
            assertEquals(expected, summary(filter), filter);
        }
        assertEquals(off, summary(OCTOBER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?from=2026-10-01", "?from=2026-10-02&to=2026-10-01", "?from=yesterday&to=2026-10-01",
            "?from=2026-10-01&to=+10000-01-01", "?from=2026-10-01&to=2026-10-31&currency=XYZ"})
    void aRangeThatMakesNoSenseIsRefused(String parameters) throws Exception {
        mockMvc.perform(get(URI.create("/v1/reports/daily_summary" + parameters.replace("+", "%2B")))
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_request"));
    }

    @Test
    void theSettingChoosesTheQuery() {
        ReadModelsConfiguration configuration = new ReadModelsConfiguration();

        assertInstanceOf(ReadModelDailySummaryQuery.class,
                configuration.dailySummaryQuery(new ReadModelsProperties(true), dsl));
        assertInstanceOf(SourceDailySummaryQuery.class,
                configuration.dailySummaryQuery(new ReadModelsProperties(false), dsl));
    }

    private String summary(String parameters) throws Exception {
        return mockMvc.perform(get("/v1/reports/daily_summary" + parameters)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andReturn().getResponse().getContentAsString();
    }

    private String pay(AuthTestSupport.NewMerchant payee, long amount, CurrencyCode currency) {
        String id = intents.create(payee.merchantId(), amount, currency, "summary test", Map.of()).id();
        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(payee.merchantId(), id,
                new PaymentConfirmations.ConfirmCommand("pm_test_visa", null, null, null));
        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        ledgers.inRetryingTransaction(() -> confirmations.finish(attempt, call));
        return id;
    }

    private void fail(long amount) {
        String id = intents.create(merchant.merchantId(), amount, CurrencyCode.CAD, "summary test", Map.of()).id();
        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant.merchantId(), id,
                new PaymentConfirmations.ConfirmCommand("pm_test_visa", null, null, null));
        ledgers.inRetryingTransaction(() -> confirmations.finish(attempt, new PaymentConfirmations.ChargeCall(
                new ProcessorClient.ChargeOutcome.Declined("do_not_honor"), 1)));
    }

    private void refund(String intent, long amount, ProcessorClient.RefundOutcome outcome) {
        Refunds.RefundPreparation preparation = refunds.prepare(merchant.merchantId(), intent, amount,
                "requested_by_customer");
        ledgers.inRetryingTransaction(() -> refunds.finish(preparation, new Refunds.RefundCall(outcome, 1)));
    }

    /** Makes refunds possible: they need funds that have settled. */
    private void fund(CurrencyCode currency) {
        post(EntryType.OPENING, "platform_equity", 1_000_000, currency);
    }

    /** The journal takes this from any client, and it is no payment. */
    private void postACaptureByHand() {
        post(EntryType.PAYMENT_CAPTURE, "platform_equity", 5_555, CurrencyCode.CAD);
    }

    private void post(EntryType type, String from, long amount, CurrencyCode currency) {
        PostResult result = ledgers.engineForMerchant(merchant.merchantId()).postWithoutFundsGuard(
                new EntryRequest(type, "summary test",
                        List.of(new PostingRequest(account(from, currency), amount, currency, Layer.POSTED),
                                new PostingRequest(account("merchant_balance", currency), -amount, currency,
                                        Layer.POSTED))));
        if (result instanceof PostResult.Rejected rejected) {
            throw new AssertionError(rejected.detail());
        }
    }

    private AccountId account(String code, CurrencyCode currency) {
        return accounts.findByCode(merchant.merchantId(), code, currency).orElseThrow().id();
    }
}
