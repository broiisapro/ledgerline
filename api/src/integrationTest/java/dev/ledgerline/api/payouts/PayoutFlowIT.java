package dev.ledgerline.api.payouts;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient.ProcessorEvent;
import dev.ledgerline.api.processor.events.PayoutEventListener;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.api.support.ContractValidation;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/**
 * The payout lifecycle of FR-1.16 (issue #92): a manual run encumbers the available balance with a
 * hold, the bank rail accepts the instruction ({@code in_transit}), the feed's {@code payout.paid}
 * posts the payout entry and releases the hold, and replaying either the request or the event
 * changes nothing.
 */
@AutoConfigureMockMvc
class PayoutFlowIT extends PostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private ProcessorClient processor;

    @Autowired
    private PayoutEventListener payoutEvents;

    @Autowired
    private Payouts payouts;

    @Autowired
    private Clock clock;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private JdbcTemplate jdbc;

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
    }

    @Test
    void aManualPayoutIsEncumberedThenPaidFromTheFeed() throws Exception {
        fundPosted(CurrencyCode.CAD, 125_000);

        MvcResult created = postPayout("{\"currency\":\"CAD\"}", "ik-" + UUID.randomUUID())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("in_transit"))
                .andExpect(jsonPath("$.amount_minor").value(125_000))
                .andExpect(jsonPath("$.hold_id").exists())
                .andExpect(jsonPath("$.entry_id").doesNotExist())
                .andExpect(ContractValidation.valid())
                .andReturn();
        String payoutId = Json.id(created.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertNotNull(payoutId, "the response carries the payout id");

        // every minor unit of available funds is encumbered by the hold while the rail works
        Account balance = balanceAccount(CurrencyCode.CAD);
        assertEquals(0L, ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).available(),
                "in_transit funds are not available");
        assertEquals(1, count("select count(*) from holds where merchant_id = ?", merchant.merchantId().value()));

        waitUntilStatus(payoutId, "paid");
        assertNotNull(jdbc.queryForObject(
                "select cursor from worker_cursors where name = 'processor_events'", String.class),
                "the consumer persisted its feed cursor");

        assertEquals("released", jdbc.queryForObject(
                "select status from holds where merchant_id = ?", String.class, merchant.merchantId().value()));
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? and type = 'PAYOUT'",
                merchant.merchantId().value()), "one payout entry");
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? and type = 'HOLD_RELEASE'",
                merchant.merchantId().value()), "one hold release");
        assertEquals(0L, ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).available());
        assertEquals(0L, ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).posted());
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());

        mockMvc.perform(get("/v1/payouts/" + payoutId)
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("paid"))
                .andExpect(jsonPath("$.processor_ref").exists())
                .andExpect(jsonPath("$.entry_id").exists())
                .andExpect(jsonPath("$.paid_at").exists())
                .andExpect(ContractValidation.valid());

        mockMvc.perform(get("/v1/payouts")
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(payoutId))
                .andExpect(ContractValidation.valid());

        // replaying the POST with the same key returns the stored response byte-for-byte
        MvcResult replay = postPayout("{\"currency\":\"CAD\"}", created.getRequest().getHeader("Idempotency-Key"))
                .andExpect(status().isCreated())
                .andExpect(ContractValidation.valid())
                .andReturn();
        assertEquals("true", replay.getResponse().getHeader("Idempotent-Replayed"));
        assertEquals(created.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8), replay.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(1, count("select count(*) from payouts where merchant_id = ?", merchant.merchantId().value()));

        // a new key for the same day is a 422, not a second payout
        postPayout("{\"currency\":\"CAD\"}", "ik-" + UUID.randomUUID())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid_request"))
                .andExpect(ContractValidation.valid());
        assertEquals(1, count("select count(*) from payouts where merchant_id = ?", merchant.merchantId().value()));
    }

    @Test
    void replayingTheFeedEventChangesNothing() throws Exception {
        fundPosted(CurrencyCode.CAD, 40_000);
        MvcResult created = postPayout("{\"currency\":\"CAD\"}", "ik-" + UUID.randomUUID())
                .andExpect(status().isCreated())
                .andReturn();
        String payoutId = Json.id(created.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        waitUntilStatus(payoutId, "paid");

        ProcessorEvent paidEvent = payoutEvent(payoutId, "payout.paid");
        assertNotNull(paidEvent, "the feed announced payout.paid");
        int entriesBefore = count("select count(*) from journal_entries where merchant_id = ? and type = 'PAYOUT'",
                merchant.merchantId().value());
        int eventsBefore = count("select count(*) from outbox_events where type = 'payout.paid' and aggregate_id = ?",
                payoutId);

        // re-delivering the same event is a no-op: the guarded transition finds the payout paid
        for (int replay = 0; replay < 2; replay++) {
            transactions.inTransaction(() -> payoutEvents.apply(paidEvent));
        }

        assertEquals(entriesBefore, count(
                "select count(*) from journal_entries where merchant_id = ? and type = 'PAYOUT'",
                merchant.merchantId().value()), "no second payout entry");
        assertEquals(eventsBefore, count(
                "select count(*) from outbox_events where type = 'payout.paid' and aggregate_id = ?", payoutId),
                "no second outbox event");
        assertEquals(0L, ledgers.forMerchant(merchant.merchantId())
                .balances(balanceAccount(CurrencyCode.CAD).id()).available());
    }

    @Test
    void aFailedPayoutReleasesTheHoldWithoutPostingAnEntry() throws Exception {
        fundPosted(CurrencyCode.CAD, 20_000);
        // the rail's answer, for a payout that was created (hold placed) and handed to it
        Payout created = payouts.create(merchant.merchantId(), CurrencyCode.CAD, null);
        ProcessorEvent failedEvent = new ProcessorEvent("evt_synthetic_payout_failed", "payout.failed",
                clock.instant(), Map.of(
                        "object_id", created.id(),
                        "processor_ref", "bank_rejected_ref",
                        "failure_code", "bank_rejected",
                        "amount_minor", 20_000L,
                        "currency", "CAD"));

        transactions.inTransaction(() -> payoutEvents.apply(failedEvent));

        Account balance = balanceAccount(CurrencyCode.CAD);
        assertEquals("released", jdbc.queryForObject(
                "select status from holds where merchant_id = ?", String.class, merchant.merchantId().value()));
        assertEquals(0, count("select count(*) from journal_entries where merchant_id = ? and type = 'PAYOUT'",
                merchant.merchantId().value()), "a failed payout posts no entry");
        assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? and type = 'HOLD_RELEASE'",
                merchant.merchantId().value()), "the hold release is the only entry");
        assertEquals(20_000L, ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).available(),
                "the released funds are available again");
        ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());

        mockMvc.perform(get("/v1/payouts/" + created.id())
                        .header(HttpHeaders.AUTHORIZATION, merchant.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("failed"))
                .andExpect(jsonPath("$.failure_code").value("bank_rejected"))
                .andExpect(jsonPath("$.paid_at").doesNotExist())
                .andExpect(ContractValidation.valid());

        // replaying the event changes nothing
        transactions.inTransaction(() -> payoutEvents.apply(failedEvent));
        assertEquals(1, count("select count(*) from outbox_events where type = 'payout.failed' and aggregate_id = ?",
                created.id()), "one payout.failed event");
    }

    @Test
    void aPayoutNeverIncludesPendingFunds() throws Exception {
        fundPosted(CurrencyCode.CAD, 100_000);
        fundPending(CurrencyCode.CAD, 50_000);

        Account balance = balanceAccount(CurrencyCode.CAD);
        assertEquals(150_000L, ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).pending());
        assertEquals(100_000L, ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).available());

        postPayout("{\"currency\":\"CAD\"}", "ik-" + UUID.randomUUID())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.amount_minor").value(100_000))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void aPayoutOverTheAvailableBalanceIsRejected() throws Exception {
        fundPosted(CurrencyCode.CAD, 10_000);

        postPayout("{\"currency\":\"CAD\",\"amount_minor\":10001}", "ik-" + UUID.randomUUID())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("insufficient_funds"))
                .andExpect(ContractValidation.valid());
        assertEquals(0, count("select count(*) from payouts where merchant_id = ?", merchant.merchantId().value()));
        assertEquals(0, count("select count(*) from holds where merchant_id = ?", merchant.merchantId().value()));
    }

    @Test
    void aPayoutWithNoAvailableFundsIsRejected() throws Exception {
        postPayout("{\"currency\":\"CAD\"}", "ik-" + UUID.randomUUID())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("insufficient_funds"))
                .andExpect(ContractValidation.valid());
    }

    @Test
    void anotherMerchantCannotSeeThePayout() throws Exception {
        fundPosted(CurrencyCode.CAD, 10_000);
        MvcResult created = postPayout("{\"currency\":\"CAD\"}", "ik-" + UUID.randomUUID())
                .andExpect(status().isCreated())
                .andReturn();
        String payoutId = Json.id(created.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        AuthTestSupport.NewMerchant other = AuthTestSupport.from(context).newMerchant();

        mockMvc.perform(get("/v1/payouts/" + payoutId)
                        .header(HttpHeaders.AUTHORIZATION, other.authorization()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(ContractValidation.valid());
    }

    private ResultActions postPayout(String body, String key) throws Exception {
        return mockMvc.perform(post("/v1/payouts")
                .header(HttpHeaders.AUTHORIZATION, merchant.authorization())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private void waitUntilStatus(String payoutId, String expected) {
        await().atMost(30, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> expected.equals(jdbc.queryForObject(
                        "select status from payouts where id = ?", String.class, payoutId)));
    }

    private ProcessorEvent payoutEvent(String payoutId, String type) {
        String cursor = null;
        for (int page = 0; page < 20; page++) {
            ProcessorClient.EventPage fetched = processor.events(cursor, 100);
            for (ProcessorEvent event : fetched.events()) {
                if (type.equals(event.type()) && payoutId.equals(String.valueOf(event.data().get("object_id")))) {
                    return event;
                }
            }
            if (fetched.events().isEmpty()) {
                return null;
            }
            cursor = fetched.events().getLast().id();
        }
        return null;
    }

    private void fundPosted(CurrencyCode currency, long amountMinor) {
        // a debit-normal asset funds the credit-normal merchant balance (the reserve pattern)
        Account source = account("reserve", currency, AccountType.ASSET);
        postTwo(EntryType.OPENING, source, balanceAccount(currency), amountMinor, currency, Layer.POSTED);
    }

    private void fundPending(CurrencyCode currency, long amountMinor) {
        Account source = account("processor_receivable", currency, AccountType.ASSET);
        postTwo(EntryType.PAYMENT_CAPTURE, source, balanceAccount(currency), amountMinor, currency, Layer.PENDING);
    }

    private void postTwo(EntryType type, Account source, Account balance, long amountMinor, CurrencyCode currency,
                         Layer layer) {
        assertTrue(ledgers.forMerchant(merchant.merchantId()).post(new EntryRequest(type, "test funding", List.of(
                new PostingRequest(source.id(), amountMinor, currency, layer),
                new PostingRequest(balance.id(), -amountMinor, currency, layer)))) instanceof PostResult.Posted,
                "test funding must post");
    }

    private Account account(String code, CurrencyCode currency, AccountType type) {
        return accounts.findByCode(merchant.merchantId(), code, currency)
                .orElseGet(() -> ledgers.forMerchant(merchant.merchantId())
                        .createAccount(new NewAccount(code, type, currency, code)));
    }

    private Account balanceAccount(CurrencyCode currency) {
        return accounts.findByCode(merchant.merchantId(), Payouts.MERCHANT_BALANCE_CODE, currency)
                .orElseThrow(() -> new IllegalStateException("no merchant_balance account in " + currency));
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    /** Minimal field reader so the test does not depend on the JSON mapper's configuration. */
    private static final class Json {

        private Json() {
        }

        static String id(String body) {
            int start = body.indexOf("\"id\":\"");
            if (start < 0) {
                return null;
            }
            int from = start + 6;
            return body.substring(from, body.indexOf('"', from));
        }
    }
}
