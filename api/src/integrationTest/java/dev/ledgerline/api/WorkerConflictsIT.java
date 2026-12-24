package dev.ledgerline.api;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.payments.PaymentRecovery;
import dev.ledgerline.api.payouts.Payout;
import dev.ledgerline.api.payouts.Payouts;
import dev.ledgerline.api.processor.EmbeddedProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.webhooks.WebhookDispatcher;
import dev.ledgerline.api.webhooks.WebhookSecretCipher;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.sim.SimulatedProcessorEngine;
import dev.ledgerline.sim.SimulationConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PostgreSQL may cancel any serializable transaction because of a concurrent one. The workers that
 * talk to the outside world must then repeat the transaction, but never the call before it: the
 * bank rail, the processor and the webhook receiver have already answered.
 */
@AutoConfigureMockMvc
@Import(WorkerConflictsIT.Conflicts.class)
@TestPropertySource(properties = "ledgerline.processor.events.enabled=false")
class WorkerConflictsIT extends PostgresIT {

    private static final IntPredicate EVERY_FIRST_ATTEMPT = transaction -> transaction % 2 == 1;
    /** The retry policy gives up after this many attempts. */
    private static final int ATTEMPTS = 8;

    @TestConfiguration(proxyBeanMethods = false)
    static class Conflicts {

        @Bean
        @Primary
        ConflictingTransactions conflictingTransactions(TransactionTemplate template) {
            return new ConflictingTransactions(template);
        }

        @Bean
        @Primary
        RecordingProcessor recordingProcessor(Clock clock) {
            return new RecordingProcessor(new EmbeddedProcessorClient(
                    SimulatedProcessorEngine.withBundledTestCards(SimulationConfig.defaults(20261017L), clock)));
        }
    }

    @Autowired
    private ConflictingTransactions transactions;

    @Autowired
    private RecordingProcessor processor;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private Payouts payouts;

    @Autowired
    private PaymentIntents intents;

    @Autowired
    private PaymentRecovery recovery;

    @Autowired
    private WebhookDispatcher dispatcher;

    @Autowired
    private WebhookSecretCipher cipher;

    @Autowired
    private EventPublisher publisher;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void onlyThisTestsWorkIsDue() {
        // the database is shared with the other test classes, and their leftovers would be counted
        jdbc.update("update webhook_deliveries set status = 'failed', next_attempt_at = null where status = 'pending'");
        jdbc.update("update processor_attempts set next_lookup_at = now() + interval '1 day' "
                + "where completed_at is null and object_type = 'payment_intent'");
        payouts.submitPending(1_000);
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
        processor.calls.clear();
    }

    @AfterEach
    void noMoreConflicts() {
        transactions.conflictOn(transaction -> false);
        processor.beforeAnswer = () -> { };
    }

    @Test
    void aPayoutIsSentOnceAndRecordedByTheSecondAttempt() {
        Payout payout = payout();
        transactions.conflictOn(EVERY_FIRST_ATTEMPT);

        assertEquals(1, payouts.submitPending(10));

        assertEquals(List.of("payout " + Payouts.processorKey(payout.id())), processor.calls);
        assertEquals("in_transit", statusOf(payout));
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());
    }

    @Test
    void aPayoutRequestIsAnsweredAfterAConflict() throws Exception {
        fund();
        processor.beforeAnswer = () -> transactions.conflictOn(EVERY_FIRST_ATTEMPT);

        String key = "ik-" + UUID.randomUUID();
        String first = createPayout(key);
        transactions.conflictOn(transaction -> false);

        assertEquals(first, createPayout(key), "the stored answer is replayed");
        assertEquals(1, processor.calls.size(), "one instruction to the bank: " + processor.calls);
    }

    @Test
    void aPayoutThatKeepsConflictingDoesNotStopTheNext() {
        Payout stuck = payout();
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD);
        Payout next = payout();
        transactions.conflictOn(transaction -> transaction <= ATTEMPTS);

        assertEquals(1, payouts.submitPending(10));
        assertEquals("pending", statusOf(stuck));
        assertEquals("in_transit", statusOf(next));

        assertEquals(1, payouts.submitPending(10), "the next pass picks it up");
        assertEquals("in_transit", statusOf(stuck));
    }

    @Test
    void anUnknownChargeIsLookedUpOnceAndCompletedByTheSecondAttempt() throws Exception {
        String intent = unknownCharge();
        transactions.conflictOn(EVERY_FIRST_ATTEMPT);

        assertEquals(1, recovery.recoverDue());

        assertEquals(List.of("lookup " + intent + ":attempt_1"), processor.calls);
        assertEquals("succeeded", statusOf(intent));
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? and type = 'PAYMENT_CAPTURE'",
                merchant.merchantId().value()));
    }

    @Test
    void aChargeThatKeepsConflictingDoesNotStopTheNext() throws Exception {
        String stuck = unknownCharge();
        String next = unknownCharge();
        // the first transaction claims both charges
        transactions.conflictOn(transaction -> transaction > 1 && transaction <= 1 + ATTEMPTS);

        assertEquals(1, recovery.recoverDue());
        assertEquals("processing", statusOf(stuck));
        assertEquals("succeeded", statusOf(next));
    }

    @Test
    void aWebhookIsSentOnceAndRecordedByTheSecondAttempt() throws Exception {
        try (Receiver receiver = new Receiver()) {
            String delivery = delivery(receiver);
            double counted = countedAttempts();
            transactions.conflictOn(EVERY_FIRST_ATTEMPT);

            assertEquals(1, dispatcher.dispatchDue());

            assertEquals(1, receiver.requests.size(), "requests sent");
            assertEquals(1, count("select count(*) from webhook_attempts where delivery_id = ?", delivery));
            assertEquals("delivered", deliveryStatus(delivery));
            assertEquals(counted + 1, countedAttempts(), "a repeated transaction is not another attempt");
        }
    }

    @Test
    void aWebhookThatKeepsConflictingDoesNotStopTheNext() throws Exception {
        try (Receiver receiver = new Receiver()) {
            String stuck = delivery(receiver);
            String next = delivery(receiver);
            jdbc.update("update webhook_deliveries set next_attempt_at = next_attempt_at - interval '1 minute' "
                    + "where id = ?", stuck);
            transactions.conflictOn(transaction -> transaction > 1 && transaction <= 1 + ATTEMPTS);

            assertEquals(2, dispatcher.dispatchDue());
            assertEquals("pending", deliveryStatus(stuck), "it is sent again once its claim runs out");
            assertEquals("delivered", deliveryStatus(next));
        }
    }

    private void fund() {
        Account balance = accounts.findByCode(merchant.merchantId(), "merchant_balance", CurrencyCode.CAD).orElseThrow();
        Account equity = accounts.findByCode(merchant.merchantId(), "platform_equity", CurrencyCode.CAD).orElseThrow();
        ledgers.engineForMerchant(merchant.merchantId()).postWithoutFundsGuard(new EntryRequest(EntryType.OPENING,
                "funds for a payout", List.of(
                        new PostingRequest(equity.id(), 10_000, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(balance.id(), -10_000, CurrencyCode.CAD, Layer.POSTED))));
    }

    private Payout payout() {
        fund();
        return payouts.create(merchant.merchantId(), CurrencyCode.CAD, 1_000L);
    }

    private String createPayout(String idempotencyKey) throws Exception {
        return mockMvc.perform(post("/v1/payouts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"CAD\",\"amount_minor\":1000}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("in_transit"))
                .andReturn().getResponse().getContentAsString();
    }

    /** A charge the processor approved but whose answer got lost, due to be looked up now. */
    private String unknownCharge() throws Exception {
        String id = intents.create(merchant.merchantId(), 10_000, CurrencyCode.CAD, "lost answer", Map.of()).id();
        mockMvc.perform(post("/v1/payment_intents/" + id + "/confirm")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                        .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payment_method\":\"pm_test_timeout\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("processing"));
        jdbc.update("update processor_attempts set next_lookup_at = created_at where object_id = ?", id);
        processor.calls.clear();
        return id;
    }

    private String delivery(Receiver receiver) {
        String endpoint = ids.next("whe");
        jdbc.update(connection -> {
            var insert = connection.prepareStatement("insert into webhook_endpoints "
                    + "(id, merchant_id, url, enabled_events, api_version, status, secret_enc) "
                    + "values (?, ?, ?, array['payment_intent.succeeded'], '2027-02-01', 'active', ?)");
            insert.setString(1, endpoint);
            insert.setString(2, merchant.merchantId().value());
            insert.setString(3, receiver.url());
            insert.setBytes(4, cipher.encrypt("a signing key of a test".getBytes(UTF_8)));
            return insert;
        });
        String payment = ids.next("pi");
        transactions.inTransaction(() -> publisher.publish(new DomainEvent("payment_intent.succeeded",
                "payment_intent", payment, merchant.merchantId(),
                Map.of("id", payment, "amount_minor", 1000, "state", "succeeded"), clock.instant())));
        String delivery = ids.next("whd");
        jdbc.update("insert into webhook_deliveries (id, endpoint_id, event_id, status, next_attempt_at) "
                + "select ?, ?, id, 'pending', now() - interval '1 second' from outbox_events where aggregate_id = ?",
                delivery, endpoint, payment);
        return delivery;
    }

    private String statusOf(Payout payout) {
        return jdbc.queryForObject("select status from payouts where id = ?", String.class, payout.id());
    }

    private String statusOf(String intent) {
        return jdbc.queryForObject("select status from payment_intents where id = ?", String.class, intent);
    }

    private String deliveryStatus(String delivery) {
        return jdbc.queryForObject("select status from webhook_deliveries where id = ?", String.class, delivery);
    }

    private int count(String sql, String argument) {
        return Optional.ofNullable(jdbc.queryForObject(sql, Integer.class, argument)).orElseThrow();
    }

    private double countedAttempts() {
        return metrics.counter("ledgerline.webhooks.attempts", "outcome", "success").count();
    }

    /** Does the work, then fails like PostgreSQL does at the commit: everything is rolled back. */
    static final class ConflictingTransactions extends TransactionHelper {

        private IntPredicate conflicts = transaction -> false;
        private Thread caller;
        private int transactions;

        ConflictingTransactions(TransactionTemplate template) {
            super(template);
        }

        /** Counts the calling thread's transactions from 1; those the rule names fail. */
        synchronized void conflictOn(IntPredicate rule) {
            caller = Thread.currentThread();
            transactions = 0;
            conflicts = rule;
        }

        private synchronized boolean nextConflicts() {
            return Thread.currentThread() == caller && conflicts.test(++transactions);
        }

        @Override
        public <T> T inTransaction(Supplier<T> work) {
            boolean conflict = nextConflicts();
            return super.inTransaction(() -> {
                T result = work.get();
                if (conflict) {
                    throw new DataAccessException("forced", new SQLException("forced", "40001")) { };
                }
                return result;
            });
        }

        @Override
        public void inTransaction(Runnable work) {
            inTransaction(() -> {
                work.run();
                return null;
            });
        }
    }

    /** The real embedded simulator, with a list of what it was asked. */
    static final class RecordingProcessor implements ProcessorClient {

        private final ProcessorClient delegate;
        private final List<String> calls = new CopyOnWriteArrayList<>();
        private volatile Runnable beforeAnswer = () -> { };

        RecordingProcessor(ProcessorClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ChargeOutcome charge(ChargeRequest request, String processorIdempotencyKey) {
            return delegate.charge(request, processorIdempotencyKey);
        }

        @Override
        public RefundOutcome refund(String chargeRef, long amountMinor, CurrencyCode currency,
                String processorIdempotencyKey) {
            return delegate.refund(chargeRef, amountMinor, currency, processorIdempotencyKey);
        }

        @Override
        public Optional<ChargeStatus> lookup(String processorIdempotencyKey) {
            calls.add("lookup " + processorIdempotencyKey);
            return delegate.lookup(processorIdempotencyKey);
        }

        @Override
        public PayoutOutcome payout(PayoutRequest request, String processorIdempotencyKey) {
            calls.add("payout " + processorIdempotencyKey);
            PayoutOutcome outcome = delegate.payout(request, processorIdempotencyKey);
            beforeAnswer.run();
            return outcome;
        }

        @Override
        public EventPage events(String afterCursor, int limit) {
            return delegate.events(afterCursor, limit);
        }

        @Override
        public SettlementFile settlement(LocalDate businessDateUtc) {
            return delegate.settlement(businessDateUtc);
        }
    }

    /** A webhook receiver that accepts everything. */
    private static final class Receiver implements AutoCloseable {

        private final HttpServer server;
        private final List<String> requests = new CopyOnWriteArrayList<>();

        Receiver() throws java.io.IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/hook", exchange -> {
                exchange.getRequestBody().readAllBytes();
                requests.add(exchange.getRequestHeaders().getFirst("webhook-id"));
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
