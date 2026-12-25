package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.payments.PaymentConfirmations;
import dev.ledgerline.api.payments.PaymentIntent;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.payments.PaymentsListQuery;
import dev.ledgerline.api.payments.Refunds;
import dev.ledgerline.api.payouts.PayoutTestClock;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.streaming.OutboxLog;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PiAction;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@code GET /v1/payment_intents} gives the same bytes with read models on and off, for payments in
 * every state the real flows leave them in.
 */
@AutoConfigureMockMvc
class PaymentsListReadModelIT extends PostgresIT {

    /** Answers from whichever query a test has chosen. */
    static final class SwitchedQuery implements PaymentsListQuery {

        private final PaymentsListQuery onSource;
        private PaymentsListQuery current;

        SwitchedQuery(PaymentsListQuery onSource) {
            this.onSource = onSource;
        }

        @Override
        public Page<PaymentIntent> list(MerchantId merchant, PaymentIntents.Filter filter, Cursor cursor, int limit) {
            return current.list(merchant, filter, cursor, limit);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Setup {

        @Bean
        @Primary
        PayoutTestClock testClock() {
            return new PayoutTestClock(Instant.parse("2026-10-17T12:00:00Z"));
        }

        /** Wraps the query the application has with read models off. */
        @Bean
        static BeanPostProcessor switchedQuery() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof PaymentsListQuery onSource ? new SwitchedQuery(onSource) : bean;
                }
            };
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
    private IdGenerator ids;
    @Autowired
    private PayoutTestClock clock;
    @Autowired
    private PaymentsListQuery served;
    @Autowired
    private PaymentsListReadModel readModel;
    @Autowired
    private PaymentsBackfill backfill;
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

    private SwitchedQuery query;
    private OutboxLog log;
    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void anEmptyReadModel() {
        query = assertInstanceOf(SwitchedQuery.class, served);
        OutboxLog.rewind(dsl, readModel.consumer());
        readModel.clear();
        log = new OutboxLog(dsl, envelopes, transactions, clock);
        merchant = AuthTestSupport.from(context).newMerchant();
        fund();
    }

    @Test
    void thePagesAreTheSameWithReadModelsOnAndOff() throws Exception {
        create(100, CurrencyCode.CAD, "never confirmed", Map.of("order", "7", "a", "é \"quoted\""));
        cancel(create(200, CurrencyCode.CAD, "canceled", Map.of()));
        begin(create(300, CurrencyCode.USD, "still processing", Map.of()));
        fail(create(400, CurrencyCode.CAD, "50%_off", Map.of()));
        log.deliverTo(readModel);
        String partly = succeed(create(10_000, CurrencyCode.CAD, "Partly refunded", Map.of()));
        String whole = succeed(create(5_000, CurrencyCode.CAD, "wholly REFUNDED", Map.of()));
        String declined = succeed(create(6_000, CurrencyCode.USD, "", Map.of()));
        String waiting = succeed(create(7_000, CurrencyCode.CAD, "refund waiting", Map.of()));
        String disputed = succeed(create(8_000, CurrencyCode.CAD, "disputed", Map.of()));
        log.deliverTo(readModel);
        clock.advance(Duration.ofHours(1));
        refunds.create(merchant.merchantId(), partly, 1_000L, "requested_by_customer");
        refunds.create(merchant.merchantId(), partly, 2_000L, "requested_by_customer");
        refunds.create(merchant.merchantId(), whole, null, "requested_by_customer");
        Refunds.RefundPreparation refused = refunds.prepare(merchant.merchantId(), declined, 500L, "duplicate");
        ledgers.inRetryingTransaction(() -> refunds.finish(refused,
                new Refunds.RefundCall(new ProcessorClient.RefundOutcome.Declined("do_not_honor"), 1)));
        refunds.prepare(merchant.merchantId(), waiting, 500L, "duplicate");
        transactions.inTransaction(() -> intents.transition(disputed, PiAction.DISPUTE_OPENED, "system", "a dispute"));
        AuthTestSupport.NewMerchant other = AuthTestSupport.from(context).newMerchant();
        intents.create(other.merchantId(), 900, CurrencyCode.CAD, "someone else's", Map.of());
        log.deliverTo(readModel);

        assertEquals(9, assertSame(""));
        for (String state : List.of("requires_payment_method", "processing", "succeeded", "failed", "canceled",
                "partially_refunded", "refunded", "disputed")) {
            assertTrue(assertSame("&status=" + state) > 0, "a payment that is " + state);
        }
        assertEquals(2, assertSame("&currency=USD"));
        assertEquals(1, assertSame("&q=wholly refunded"));
        assertEquals(1, assertSame("&q=" + partly.toUpperCase(Locale.ROOT)));
        assertSame("&q=50%25_o");
        assertEquals(0, assertSame("&q=nothing like it"));
        assertSame("&created_from=2026-10-17T12:00:00Z&created_to=2026-10-17T12:30:00Z");
        assertSamePages(2);
        assertSamePages(9);
    }

    @Test
    void anUnknownCursorIsRefusedByBoth() throws Exception {
        String foreign = intents.create(AuthTestSupport.from(context).newMerchant().merchantId(), 900,
                CurrencyCode.CAD, "someone else's", Map.of()).id();
        log.deliverTo(readModel);

        for (PaymentsListQuery each : List.of(query.onSource, new ReadModelPaymentsListQuery(dsl))) {
            query.current = each;
            mockMvc.perform(get("/v1/payment_intents?cursor=" + foreign)
                            .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void aPaymentFromBeforeTheEventsIsFilledIn() throws Exception {
        String old = createBeforeTheEvents();
        String known = create(2_000, CurrencyCode.CAD, "known", Map.of());

        assertTrue(backfill.publishMissing() >= 1);
        assertEquals(0, backfill.publishMissing(), "a second run finds nothing");

        assertEquals(1, events(old));
        assertEquals(1, events(known));
        log.deliverTo(readModel);
        assertEquals(2, assertSame(""));
    }

    @Test
    void aPaymentThatChangesDuringTheBackfillKeepsItsOwnEvent() throws Exception {
        String old = createBeforeTheEvents();
        CountDownLatch changed = new CountDownLatch(1);
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            Future<?> change = other.submit(() -> transactions.inTransaction(() -> {
                intents.recordPaymentMethod(old, "visa", "4242", 12, 2030);
                changed.countDown();
                LockSupport.parkNanos(Duration.ofMillis(700).toNanos());
            }));
            assertTrue(changed.await(10, TimeUnit.SECONDS));
            backfill.publishMissing();
            change.get(10, TimeUnit.SECONDS);
        }

        assertEquals(1, events(old));
        log.deliverTo(readModel);
        assertEquals(1, assertSame(""));
    }

    /** As the previous version of the application left it. */
    private String createBeforeTheEvents() {
        String id = ids.next("pi");
        OffsetDateTime now = clock.instant().atOffset(ZoneOffset.UTC);
        dsl.insertInto(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.ID, id)
                .set(PAYMENT_INTENTS.MERCHANT_ID, merchant.merchantId().value())
                .set(PAYMENT_INTENTS.AMOUNT_MINOR, 1_000L)
                .set(PAYMENT_INTENTS.CURRENCY, "CAD")
                .set(PAYMENT_INTENTS.STATUS, "requires_payment_method")
                .set(PAYMENT_INTENTS.DESCRIPTION, "older than the events")
                .set(PAYMENT_INTENTS.CREATED_AT, now)
                .set(PAYMENT_INTENTS.UPDATED_AT, now)
                .execute();
        return id;
    }

    private int events(String payment) {
        return dsl.fetchCount(OUTBOX_EVENTS, OUTBOX_EVENTS.AGGREGATE_ID.eq(payment)
                .and(OUTBOX_EVENTS.AGGREGATE_TYPE.eq(PaymentsListReadModel.AGGREGATE_TYPE)));
    }

    /** Compares the two answers and returns how many payments they list. */
    private int assertSame(String filter) throws Exception {
        query.current = query.onSource;
        String off = page("?limit=50" + filter);
        query.current = new ReadModelPaymentsListQuery(dsl);
        assertEquals(off, page("?limit=50" + filter), filter);
        return JsonPath.<List<?>>read(off, "$.data").size();
    }

    private void assertSamePages(int limit) throws Exception {
        String cursor = null;
        do {
            String parameters = "?limit=" + limit + (cursor == null ? "" : "&cursor=" + cursor);
            query.current = query.onSource;
            String off = page(parameters);
            query.current = new ReadModelPaymentsListQuery(dsl);
            assertEquals(off, page(parameters), parameters);
            cursor = (String) JsonPath.<Map<String, Object>>read(off, "$").get("next_cursor");
        } while (cursor != null);
    }

    private String page(String parameters) throws Exception {
        return mockMvc.perform(get("/v1/payment_intents" + parameters)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(ContractValidation.valid())
                .andReturn().getResponse().getContentAsString();
    }

    private String create(long amount, CurrencyCode currency, String description, Map<String, String> metadata) {
        clock.advance(Duration.ofSeconds(1));
        return intents.create(merchant.merchantId(), amount, currency, description, metadata).id();
    }

    private void cancel(String id) {
        intents.cancel(merchant.merchantId(), id, "not wanted");
    }

    private PaymentConfirmations.ChargeAttempt begin(String id) {
        return confirmations.begin(merchant.merchantId(), id,
                new PaymentConfirmations.ConfirmCommand("pm_test_visa", null, null, null));
    }

    private String succeed(String id) {
        PaymentConfirmations.ChargeAttempt attempt = begin(id);
        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        ledgers.inRetryingTransaction(() -> confirmations.finish(attempt, call));
        return id;
    }

    private void fail(String id) {
        PaymentConfirmations.ChargeAttempt attempt = begin(id);
        ledgers.inRetryingTransaction(() -> confirmations.finish(attempt, new PaymentConfirmations.ChargeCall(
                new ProcessorClient.ChargeOutcome.Declined("do_not_honor"), 1)));
    }

    /** Makes refunds possible: they need funds that have settled. */
    private void fund() {
        for (CurrencyCode currency : List.of(CurrencyCode.CAD, CurrencyCode.USD)) {
            PostResult result = ledgers.engineForMerchant(merchant.merchantId()).postWithoutFundsGuard(
                    new EntryRequest(EntryType.OPENING, "list test", List.of(
                            new PostingRequest(accounts.findByCode(merchant.merchantId(), "platform_equity", currency)
                                    .orElseThrow().id(), 1_000_000, currency, Layer.POSTED),
                            new PostingRequest(accounts.findByCode(merchant.merchantId(), "merchant_balance", currency)
                                    .orElseThrow().id(), -1_000_000, currency, Layer.POSTED))));
            if (result instanceof PostResult.Rejected rejected) {
                throw new AssertionError(rejected.detail());
            }
        }
    }
}
