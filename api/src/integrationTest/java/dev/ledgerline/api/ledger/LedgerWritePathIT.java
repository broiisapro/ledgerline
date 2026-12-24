package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.RejectionCode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The Postgres write path of issue #23: a single post round-trips, the funds guard and effective
 * time behave exactly like the in-memory reference model, and the transaction rules hold — a post
 * joins the caller's transaction, a standalone post retries its own, and a conflict inside a
 * caller's transaction propagates instead of retrying underneath it. Under the pessimistic strategy
 * both writes wait for the lock instead, and succeed at the first attempt.
 */
class LedgerWritePathIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final Layer POSTED = Layer.POSTED;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private LedgerWriter writer;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private ConcurrencyRetryPolicy retryPolicy;

    @Autowired
    private ConcurrencyStrategy strategy;

    @Autowired
    private JdbcTemplate jdbc;

    private JooqLedgerService engine(Clock clock, MerchantId merchant) {
        return new JooqLedgerService(dsl, writer, clock, retryPolicy, transactions, ids, metrics, strategy)
                .forMerchant(merchant);
    }

    private MerchantId newMerchant(String name) {
        MerchantId merchant = ids.merchantId();
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(), name);
        return merchant;
    }

    private Account newAccount(JooqLedgerService ledger, String code, AccountType type, CurrencyCode currency) {
        return newAccount(ledger, code, type, currency, 0L);
    }

    private Account newAccount(JooqLedgerService ledger, String code, AccountType type, CurrencyCode currency,
                               long overdraftLimitMinor) {
        return ledger.createAccount(new NewAccount(code, type, currency, code, overdraftLimitMinor, Map.of()));
    }

    private static EntryRequest transfer(AccountId from, AccountId to, long amountMinor) {
        return new EntryRequest(EntryType.TRANSFER, "transfer", List.of(
                new PostingRequest(to, amountMinor, CAD, POSTED),
                new PostingRequest(from, -amountMinor, CAD, POSTED)));
    }

    private static EntryRequest opening(AccountId debit, AccountId credit, long amountMinor) {
        return new EntryRequest(EntryType.OPENING, "opening", List.of(
                new PostingRequest(debit, amountMinor, CAD, POSTED),
                new PostingRequest(credit, -amountMinor, CAD, POSTED)));
    }

    @Test
    void createAccountAndPostRoundTripThroughPostgres() {
        MerchantId merchant = newMerchant("round trip");
        TestClock clock = TestClock.at(Instant.parse("2026-10-17T14:03:21.123456Z"));
        JooqLedgerService ledger = engine(clock, merchant);

        Account receivable = newAccount(ledger, "processor_receivable", AccountType.ASSET, CAD);
        Account merchantBalance = newAccount(ledger, "merchant_balance", AccountType.LIABILITY, CAD);

        assertTrue(receivable.id().value().startsWith("acct_"), "ids keep the contract's prefix");
        assertEquals(merchant.value(), jdbc.queryForObject(
                "select merchant_id from accounts where id = ?", String.class, receivable.id().value()));
        assertEquals(0L, version(receivable.id()), "createAccount opens the projection at version 0");
        assertEquals(Instant.EPOCH, lastEffectiveAt(receivable.id()));

        PostResult result = ledger.post(new EntryRequest(EntryType.TRANSFER, "Move 10.00 CAD", List.of(
                new PostingRequest(receivable.id(), 1000, CAD, POSTED),
                new PostingRequest(merchantBalance.id(), -1000, CAD, POSTED)), Optional.empty(),
                Map.of("trace", "t1")));

        PostResult.Posted posted = assertInstanceOf(PostResult.Posted.class, result);
        assertFalse(posted.overdrawnByForcedEntry());
        JournalEntry entry = posted.entry();
        assertEquals(clock.instant(), entry.effectiveAt());
        assertEquals(clock.instant(), entry.createdAt());
        assertEquals(2, entry.postings().size());

        assertEquals(merchant.value(), jdbc.queryForObject(
                "select merchant_id from journal_entries where id = ?", String.class, entry.id().value()));
        assertEquals(2, jdbc.queryForObject(
                "select count(*) from postings where entry_id = ?", Integer.class, entry.id().value()));
        assertEquals("t1", jdbc.queryForObject(
                "select metadata ->> 'trace' from journal_entries where id = ?", String.class, entry.id().value()));
        assertEquals(1000L, postedMinor(receivable.id()));
        assertEquals(-1000L, postedMinor(merchantBalance.id()));
        assertEquals(1L, version(receivable.id()));
        assertEquals(clock.instant(), lastEffectiveAt(receivable.id()));
        assertEquals(2, jdbc.queryForObject(
                "select count(distinct id) from postings where entry_id = ?", Integer.class, entry.id().value()));
    }

    @Test
    void duplicateAccountCodeInTheSameCurrencyIsRejected() {
        JooqLedgerService ledger = engine(TestClock.at(Instant.parse("2026-10-17T00:00:00Z")),
                newMerchant("duplicates"));
        newAccount(ledger, "merchant_balance", AccountType.LIABILITY, CAD);

        assertThrows(IllegalArgumentException.class,
                () -> newAccount(ledger, "merchant_balance", AccountType.LIABILITY, CAD));
        newAccount(ledger, "merchant_balance", AccountType.LIABILITY, CurrencyCode.USD);
    }

    @Test
    void availableBalanceGuardRejectsOverdraftUnlessTheEntryTypeIsForced() {
        MerchantId merchant = newMerchant("guard");
        JooqLedgerService ledger = engine(TestClock.at(Instant.parse("2026-10-17T00:00:00Z")), merchant);
        Account source = newAccount(ledger, "source", AccountType.ASSET, CAD);
        Account sink = newAccount(ledger, "sink", AccountType.ASSET, CAD);
        Account equity = newAccount(ledger, "opening_equity", AccountType.EQUITY, CAD);
        assertInstanceOf(PostResult.Posted.class, ledger.post(opening(source.id(), equity.id(), 1000)));

        PostResult rejected = ledger.post(transfer(source.id(), sink.id(), 1001));

        PostResult.Rejected insufficient = assertInstanceOf(PostResult.Rejected.class, rejected);
        assertEquals(RejectionCode.INSUFFICIENT_FUNDS, insufficient.code());
        assertEquals(1000L, postedMinor(source.id()), "a rejected entry changes nothing");
        assertEquals(0L, postedMinor(sink.id()));
        assertEquals(1L, version(source.id()));

        PostResult forced = ledger.post(new EntryRequest(EntryType.PROCESSOR_ADJUSTMENT, "adjustment", List.of(
                new PostingRequest(source.id(), -2000, CAD, POSTED),
                new PostingRequest(sink.id(), 2000, CAD, POSTED))));

        PostResult.Posted adjustment = assertInstanceOf(PostResult.Posted.class, forced);
        assertTrue(adjustment.overdrawnByForcedEntry(), "a forced entry that overdraws is flagged (FR-1.6)");
        assertTrue(adjustment.entry().forced());
        assertEquals(-1000L, postedMinor(source.id()));
    }

    @Test
    void overdraftLimitRaisesTheFloorTheGuardEnforces() {
        JooqLedgerService ledger = engine(TestClock.at(Instant.parse("2026-10-17T00:00:00Z")),
                newMerchant("overdraft limit"));
        Account limited = newAccount(ledger, "limited", AccountType.ASSET, CAD, 500);
        Account sink = newAccount(ledger, "sink", AccountType.ASSET, CAD);
        Account equity = newAccount(ledger, "opening_equity", AccountType.EQUITY, CAD);
        assertInstanceOf(PostResult.Posted.class, ledger.post(opening(limited.id(), equity.id(), 100)));

        PostResult.Rejected rejected = assertInstanceOf(PostResult.Rejected.class,
                ledger.post(transfer(limited.id(), sink.id(), 601)));
        assertEquals(RejectionCode.INSUFFICIENT_FUNDS, rejected.code());

        assertInstanceOf(PostResult.Posted.class, ledger.post(transfer(limited.id(), sink.id(), 600)));
        assertEquals(-500L, postedMinor(limited.id()), "the overdraft limit is the floor");
    }

    @Test
    void rejectionCodesCoverUnknownAccountsMismatchesZeroAndUnbalanced() {
        JooqLedgerService ledger = engine(TestClock.at(Instant.parse("2026-10-17T00:00:00Z")),
                newMerchant("rejections"));
        Account own = newAccount(ledger, "own", AccountType.ASSET, CAD);
        Account usd = newAccount(ledger, "usd", AccountType.ASSET, CurrencyCode.USD);
        JooqLedgerService otherMerchant = engine(TestClock.at(Instant.parse("2026-10-17T00:00:00Z")),
                newMerchant("other merchant"));
        Account foreign = newAccount(otherMerchant, "foreign", AccountType.ASSET, CAD);
        AccountId missing = new AccountId("acct_" + "z".repeat(26));

        assertEquals(RejectionCode.UNKNOWN_ACCOUNT, rejectedCode(ledger, transfer(foreign.id(), own.id(), 10)));
        assertEquals(RejectionCode.UNKNOWN_ACCOUNT, rejectedCode(ledger, transfer(missing, own.id(), 10)));
        assertEquals(RejectionCode.CURRENCY_MISMATCH, rejectedCode(ledger, new EntryRequest(EntryType.TRANSFER,
                "wrong currency", List.of(new PostingRequest(own.id(), 10, CurrencyCode.USD, POSTED),
                new PostingRequest(usd.id(), -10, CurrencyCode.USD, POSTED)))));
        assertEquals(RejectionCode.ZERO_AMOUNT, rejectedCode(ledger, new EntryRequest(EntryType.TRANSFER,
                "zero", List.of(new PostingRequest(own.id(), 10, CAD, POSTED),
                new PostingRequest(usd.id(), 0, CurrencyCode.USD, POSTED),
                new PostingRequest(own.id(), -10, CAD, POSTED)))));
        assertEquals(RejectionCode.UNBALANCED, rejectedCode(ledger, new EntryRequest(EntryType.TRANSFER,
                "unbalanced", List.of(new PostingRequest(own.id(), 10, CAD, POSTED),
                new PostingRequest(own.id(), -9, CAD, POSTED)))));
        assertEquals(RejectionCode.UNBALANCED, rejectedCode(ledger, new EntryRequest(EntryType.TRANSFER,
                "one posting", List.of(new PostingRequest(own.id(), 10, CAD, POSTED)))));
    }

    @Test
    void effectiveAtIsMonotonePerTouchedAccountEvenWhenTheClockMovesBackwards() {
        TestClock clock = TestClock.at(Instant.parse("2026-10-17T12:00:00Z"));
        JooqLedgerService ledger = engine(clock, newMerchant("monotone"));
        Account a = newAccount(ledger, "a", AccountType.ASSET, CAD);
        Account b = newAccount(ledger, "b", AccountType.ASSET, CAD);
        Account equity = newAccount(ledger, "opening_equity", AccountType.EQUITY, CAD);
        assertInstanceOf(PostResult.Posted.class, ledger.post(opening(a.id(), equity.id(), 1000)));

        assertEquals(clock.instant(), postedEntry(ledger.post(transfer(a.id(), b.id(), 10))).effectiveAt());

        clock.set(clock.instant().minusSeconds(3600));
        assertEquals(Instant.parse("2026-10-17T12:00:00Z"),
                postedEntry(ledger.post(transfer(a.id(), b.id(), 10))).effectiveAt(),
                "the clock moved back; the entry keeps the account's last effective time");

        clock.set(clock.instant().plusSeconds(7200));
        Instant forward = clock.instant();
        assertEquals(forward, postedEntry(ledger.post(transfer(a.id(), b.id(), 10))).effectiveAt());

        clock.set(Instant.parse("2026-10-17T12:00:00Z"));
        assertEquals(forward, postedEntry(ledger.post(transfer(a.id(), b.id(), 10))).effectiveAt(),
                "both accounts are already at the later instant");
        assertEquals(forward, lastEffectiveAt(a.id()));
        assertEquals(forward, lastEffectiveAt(b.id()));
    }

    @Test
    void postInsideACallersTransactionRollsBackWithIt() {
        JooqLedgerService ledger = engine(TestClock.at(Instant.parse("2026-10-17T00:00:00Z")),
                newMerchant("caller transaction"));
        Account source = newAccount(ledger, "source", AccountType.ASSET, CAD);
        Account sink = newAccount(ledger, "sink", AccountType.ASSET, CAD);

        assertThrows(IllegalStateException.class, () -> transactions.inTransaction(() -> {
            ledger.post(transfer(source.id(), sink.id(), 25));
            throw new IllegalStateException("the business step failed after the ledger write");
        }));

        assertEquals(0, jdbc.queryForObject("select count(*) from postings where account_id = ?",
                Integer.class, source.id().value()));
        assertEquals(0L, postedMinor(source.id()));
        assertEquals(0L, version(source.id()));
    }

    @Test
    void aStandalonePostRetriesItsOwnTransactionAndCommitsExactlyOnce() throws Exception {
        MerchantId merchant = newMerchant("standalone retry");
        SimpleMeterRegistry localMetrics = new SimpleMeterRegistry();
        ConcurrencyRetryPolicy localRetryPolicy = new ConcurrencyRetryPolicy(5, 200, 8, Thread::sleep, localMetrics);
        JooqLedgerService ledger = new JooqLedgerService(dsl, writer, Clock.systemUTC(), localRetryPolicy,
                transactions, ids, localMetrics, strategy).forMerchant(merchant);
        Account source = newAccount(ledger, "source", AccountType.ASSET, CAD);
        Account sink = newAccount(ledger, "sink", AccountType.ASSET, CAD);
        Account equity = newAccount(ledger, "opening_equity", AccountType.EQUITY, CAD);
        assertInstanceOf(PostResult.Posted.class, ledger.post(opening(source.id(), equity.id(), 1000)));

        ExecutorService blocker = Executors.newSingleThreadExecutor();
        CountDownLatch lockHeld = new CountDownLatch(1);
        try {
            Future<?> held = blocker.submit(() -> transactions.inTransaction(() -> {
                jdbc.update("UPDATE account_balances SET version = version + 1 WHERE account_id = ?",
                        source.id().value());
                lockHeld.countDown();
                sleep(1000);
            }));
            assertTrue(lockHeld.await(10, TimeUnit.SECONDS), "the competing transaction must hold the row lock");

            PostResult result = ledger.post(transfer(source.id(), sink.id(), 100));

            assertInstanceOf(PostResult.Posted.class, result);
            held.get(10, TimeUnit.SECONDS);
        } finally {
            blocker.shutdownNow();
        }

        double retries = localMetrics.counter("ledgerline.concurrency.retries").count();
        if (strategy == ConcurrencyStrategy.PESSIMISTIC) {
            assertEquals(0.0, retries, "a post that waited for the lock has nothing to retry");
        } else {
            assertTrue(retries >= 1.0, "the first attempt must lose the race and be retried");
        }
        assertEquals(1, jdbc.queryForObject("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'TRANSFER'", Integer.class, merchant.value()));
        assertEquals(900L, postedMinor(source.id()));
    }

    @Test
    void aConflictInsideACallersTransactionPropagatesInsteadOfRetrying() throws Exception {
        MerchantId merchant = newMerchant("caller conflict");
        JooqLedgerService ledger = engine(Clock.systemUTC(), merchant);
        Account source = newAccount(ledger, "source", AccountType.ASSET, CAD);
        Account sink = newAccount(ledger, "sink", AccountType.ASSET, CAD);
        Account equity = newAccount(ledger, "opening_equity", AccountType.EQUITY, CAD);
        assertInstanceOf(PostResult.Posted.class, ledger.post(opening(source.id(), equity.id(), 1000)));

        ExecutorService blocker = Executors.newSingleThreadExecutor();
        CountDownLatch lockHeld = new CountDownLatch(1);
        try {
            Future<?> held = blocker.submit(() -> transactions.inTransaction(() -> {
                jdbc.update("UPDATE account_balances SET version = version + 1 WHERE account_id = ?",
                        source.id().value());
                lockHeld.countDown();
                sleep(1000);
            }));
            assertTrue(lockHeld.await(10, TimeUnit.SECONDS), "the competing transaction must hold the row lock");

            if (strategy == ConcurrencyStrategy.PESSIMISTIC) {
                assertInstanceOf(PostResult.Posted.class, transactions.inTransaction(
                        () -> ledger.post(transfer(source.id(), sink.id(), 100))));
                assertEquals(3L, version(source.id()), "opening, competing update and post, one after the other");
            } else {
                assertThrows(ConcurrencyConflictException.class, () -> transactions.inTransaction(
                        () -> ledger.post(transfer(source.id(), sink.id(), 100))));
            }
            held.get(10, TimeUnit.SECONDS);
        } finally {
            blocker.shutdownNow();
        }

        int committed = strategy == ConcurrencyStrategy.PESSIMISTIC ? 1 : 0;
        assertEquals(committed, jdbc.queryForObject("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'TRANSFER'", Integer.class, merchant.value()),
                "the transaction owner's rollback discards the failed attempt");
    }

    private static RejectionCode rejectedCode(JooqLedgerService ledger, EntryRequest request) {
        PostResult result = ledger.post(request);
        return assertInstanceOf(PostResult.Rejected.class, result).code();
    }

    private static JournalEntry postedEntry(PostResult result) {
        return assertInstanceOf(PostResult.Posted.class, result).entry();
    }

    private long postedMinor(AccountId id) {
        return jdbc.queryForObject("select posted from account_balances where account_id = ?", Long.class, id.value());
    }

    private long version(AccountId id) {
        return jdbc.queryForObject("select version from account_balances where account_id = ?", Long.class, id.value());
    }

    private Instant lastEffectiveAt(AccountId id) {
        return jdbc.queryForObject("select last_effective_at from account_balances where account_id = ?",
                OffsetDateTime.class, id.value()).toInstant();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
