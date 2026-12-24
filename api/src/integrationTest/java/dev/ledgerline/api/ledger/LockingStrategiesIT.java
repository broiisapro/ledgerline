package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.RejectionCode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Each {@link ConcurrencyStrategy} against PostgreSQL, whichever one the application runs with: the
 * engines here are built per test, with the transactions their strategy asks for.
 */
class LockingStrategiesIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final int MAX_ATTEMPTS = 3;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private LedgerWriter writer;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ConcurrencyStrategy applicationStrategy;

    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final ExecutorService threads = Executors.newFixedThreadPool(2);

    @AfterEach
    void stopThreads() throws InterruptedException {
        threads.shutdownNow();
        assertTrue(threads.awaitTermination(30, TimeUnit.SECONDS), "the writers must stop");
    }

    /** Without this, a run of the suite with {@code -Pledgerline.concurrency} could test the default. */
    @Test
    void theApplicationRunsTheStrategyTheBuildAskedFor() {
        assertEquals(ConcurrencyStrategy.parse(System.getProperty("ledgerline.concurrency", "optimistic")),
                applicationStrategy);
    }

    /**
     * Two writers each spend 80 of the same 100. The first one to have read the balance waits until
     * the second has read it too or is queued behind the first one's lock, so the race happens
     * on every run.
     */
    @ParameterizedTest
    @EnumSource(ConcurrencyStrategy.class)
    void twoWritersCannotSpendTheSameMoney(ConcurrencyStrategy strategy) throws Exception {
        AtomicInteger reads = new AtomicInteger();
        AtomicBoolean secondWaitedForTheLock = new AtomicBoolean();
        Books books = books(strategy, MAX_ATTEMPTS + 5, accounts -> {
            if (reads.incrementAndGet() == 1) {
                await("the second writer to read or to wait", () -> {
                    secondWaitedForTheLock.set(someoneWaitsForThisTransaction());
                    return reads.get() > 1 || secondWaitedForTheLock.get();
                });
            }
        });

        List<PostResult> results = together(
                () -> books.ledger.post(transfer(books.a, books.b, 80)),
                () -> books.ledger.post(transfer(books.a, books.b, 80)));

        assertEquals(1, results.stream().filter(PostResult.Posted.class::isInstance).count(), results.toString());
        assertEquals(1, results.stream()
                .filter(result -> result instanceof PostResult.Rejected rejected
                        && rejected.code() == RejectionCode.INSUFFICIENT_FUNDS)
                .count(), results.toString());
        assertEquals(20L, posted(books.a));
        assertEquals(80L, posted(books.b));
        if (strategy == ConcurrencyStrategy.PESSIMISTIC) {
            assertTrue(secondWaitedForTheLock.get(), "the second writer queues for the row lock");
            assertEquals(0.0, books.retries(), "a writer that waited has nothing to retry");
        } else {
            assertEquals(1.0, books.retries(), "the writer that lost runs once more");
        }
    }

    /** Every attempt loses, so the write gives up after the last one and leaves nothing behind. */
    @ParameterizedTest
    @EnumSource(ConcurrencyStrategy.class)
    void givesUpWhenEveryAttemptLoses(ConcurrencyStrategy strategy) throws Exception {
        AtomicBoolean compete = new AtomicBoolean();
        AtomicInteger attempts = new AtomicInteger();
        Books books = books(strategy, MAX_ATTEMPTS, accounts -> {
            if (!compete.get()) {
                return;
            }
            attempts.incrementAndGet();
            if (strategy == ConcurrencyStrategy.PESSIMISTIC) {
                // Nobody can change a locked row; what is left to lose is a deadlock.
                jdbc.execute("DO $$ BEGIN RAISE EXCEPTION 'chosen as the victim' USING ERRCODE = '40P01'; END $$");
            } else {
                inAnotherTransaction(() -> jdbc.update(
                        "UPDATE account_balances SET version = version + 1 WHERE account_id = ?",
                        accounts.getFirst().value()));
            }
        });
        compete.set(true);

        assertThrows(ConcurrencyConflictException.class, () -> books.ledger.post(transfer(books.a, books.b, 10)));

        assertEquals(MAX_ATTEMPTS, attempts.get());
        assertEquals(MAX_ATTEMPTS - 1.0, books.retries());
        assertEquals(100L, posted(books.a));
        assertEquals(0L, posted(books.b));
        assertEquals(0, transfersOf(books));

        compete.set(false);
        assertInstanceOf(PostResult.Posted.class, books.ledger.post(transfer(books.a, books.b, 10)),
                "the next write is unaffected");
    }

    /** Inside a caller's transaction the caller has to retry, and it sees the same exception. */
    @ParameterizedTest
    @EnumSource(value = ConcurrencyStrategy.class, names = {"OPTIMISTIC", "SERIALIZABLE"})
    void aConflictInACallersTransactionIsLeftToTheCaller(ConcurrencyStrategy strategy) throws Exception {
        AtomicBoolean compete = new AtomicBoolean();
        Books books = books(strategy, MAX_ATTEMPTS, accounts -> {
            if (compete.get()) {
                inAnotherTransaction(() -> jdbc.update(
                        "UPDATE account_balances SET version = version + 1 WHERE account_id = ?",
                        accounts.getFirst().value()));
            }
        });
        compete.set(true);

        assertThrows(ConcurrencyConflictException.class, () -> books.transactions.inTransaction(
                () -> books.ledger.post(transfer(books.a, books.b, 10))));

        assertEquals(0.0, books.retries());
        assertEquals(0, transfersOf(books));
    }

    @Test
    void serializableRefusesToPostInAWeakerTransaction() throws Exception {
        Books books = books(ConcurrencyStrategy.SERIALIZABLE, MAX_ATTEMPTS, ProjectionWriteSeam.NONE);
        TransactionHelper weaker = new TransactionHelper(
                ConcurrencyStrategy.OPTIMISTIC.transactionTemplate(transactionManager));

        assertThrows(IllegalStateException.class,
                () -> weaker.inTransaction(() -> books.ledger.post(transfer(books.a, books.b, 10))));

        assertEquals(0, transfersOf(books));
    }

    /**
     * The order that rules out a deadlock between two entries. The lower account is held by someone
     * else; an entry that lists the higher one first must queue for the lower one without having
     * locked the higher one yet.
     */
    @Test
    void pessimisticLocksTheLowerAccountFirstWhateverOrderThePostingsHave() throws Exception {
        Books books = books(ConcurrencyStrategy.PESSIMISTIC, MAX_ATTEMPTS, ProjectionWriteSeam.NONE);
        AccountId lower = books.a.value().compareTo(books.b.value()) < 0 ? books.a : books.b;
        AccountId higher = lower.equals(books.a) ? books.b : books.a;
        EntryRequest higherFirst = new EntryRequest(EntryType.TRANSFER, "higher account first", List.of(
                new PostingRequest(higher, higher.equals(books.a) ? -10 : 10, CAD, Layer.POSTED),
                new PostingRequest(lower, lower.equals(books.a) ? -10 : 10, CAD, Layer.POSTED)));

        Future<PostResult> waiting = books.transactions.inTransaction(() -> {
            lock(lower);
            Future<PostResult> post = threads.submit(() -> books.ledger.post(higherFirst));
            await("the entry to queue for the lower account", this::someoneWaitsForThisTransaction);
            assertEquals(1, jdbc.queryForList(
                    "SELECT 1 FROM account_balances WHERE account_id = ? FOR UPDATE SKIP LOCKED",
                    higher.value()).size(), "the higher account must still be free");
            return post;
        });

        assertInstanceOf(PostResult.Posted.class, waiting.get(30, TimeUnit.SECONDS));
    }

    @Test
    void pessimisticTransfersInOppositeDirectionsNeverDeadlock() throws Exception {
        Books books = books(ConcurrencyStrategy.PESSIMISTIC, MAX_ATTEMPTS, ProjectionWriteSeam.NONE);
        int transfers = 200;

        together(() -> repeat(transfers, () -> books.ledger.post(transfer(books.a, books.b, 1))),
                () -> repeat(transfers, () -> books.ledger.post(transfer(books.b, books.a, 1))));

        assertEquals(0.0, books.retries(), "a deadlock would have been retried");
        assertEquals(100L, posted(books.a) + posted(books.b));
    }

    /**
     * The order holds within one entry. A transaction that posts several entries can still meet
     * another one coming the other way; PostgreSQL then cancels one of them and it runs again.
     */
    @Test
    void aDeadlockBetweenTwoTransactionsWithSeveralEntriesIsRetried() throws Exception {
        Books books = books(ConcurrencyStrategy.PESSIMISTIC, MAX_ATTEMPTS, ProjectionWriteSeam.NONE);
        AccountId c = books.account("c", AccountType.ASSET);
        AccountId d = books.account("d", AccountType.ASSET);
        CyclicBarrier bothHoldTheirFirstEntry = new CyclicBarrier(2);
        AtomicInteger arrivals = new AtomicInteger();
        Runnable meet = () -> {
            if (arrivals.incrementAndGet() <= 2) {
                try {
                    bothHoldTheirFirstEntry.await(30, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new IllegalStateException("the other transaction never arrived", failure);
                }
            }
        };

        List<PostResult> results = together(
                () -> books.retryPolicy.retry(() -> books.transactions.inTransaction(() -> {
                    books.ledger.postWithoutFundsGuard(transfer(books.a, books.b, 1));
                    meet.run();
                    return books.ledger.postWithoutFundsGuard(transfer(c, d, 1));
                })),
                () -> books.retryPolicy.retry(() -> books.transactions.inTransaction(() -> {
                    books.ledger.postWithoutFundsGuard(transfer(c, d, 1));
                    meet.run();
                    return books.ledger.postWithoutFundsGuard(transfer(books.a, books.b, 1));
                })));

        assertTrue(results.stream().allMatch(PostResult.Posted.class::isInstance), results.toString());
        assertEquals(1.0, books.retries(), "one of the two was cancelled and ran again");
        assertEquals(2L, posted(books.b));
        assertEquals(2L, posted(d));
    }

    /** A merchant with account {@code a} holding 100 and an empty account {@code b}. */
    private Books books(ConcurrencyStrategy strategy, int maxAttempts, ProjectionWriteSeam seam) {
        MerchantId merchant = ids.merchantId();
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(), "locking " + strategy);
        TransactionHelper transactions = new TransactionHelper(strategy.transactionTemplate(transactionManager));
        ConcurrencyRetryPolicy retryPolicy = new ConcurrencyRetryPolicy(5, 200, maxAttempts, Thread::sleep, metrics);
        AtomicBoolean opened = new AtomicBoolean();
        JooqLedgerService ledger = new JooqLedgerService(dsl, writer, Clock.systemUTC(), retryPolicy, transactions,
                ids, metrics, strategy, accounts -> {
                    if (opened.get()) {
                        seam.afterProjectionRead(accounts);
                    }
                }, null).forMerchant(merchant);
        Books books = new Books(merchant, ledger, transactions, retryPolicy,
                account(ledger, "a", AccountType.ASSET), account(ledger, "b", AccountType.ASSET), metrics);
        AccountId equity = account(ledger, "opening_equity", AccountType.EQUITY);
        assertInstanceOf(PostResult.Posted.class, ledger.post(new EntryRequest(EntryType.OPENING, "opening", List.of(
                new PostingRequest(books.a, 100, CAD, Layer.POSTED),
                new PostingRequest(equity, -100, CAD, Layer.POSTED)))));
        opened.set(true);
        return books;
    }

    private static AccountId account(JooqLedgerService ledger, String code, AccountType type) {
        return ledger.createAccount(new NewAccount(code, type, CAD, code)).id();
    }

    private static EntryRequest transfer(AccountId from, AccountId to, long amountMinor) {
        return new EntryRequest(EntryType.TRANSFER, "transfer", List.of(
                new PostingRequest(to, amountMinor, CAD, Layer.POSTED),
                new PostingRequest(from, -amountMinor, CAD, Layer.POSTED)));
    }

    private void lock(AccountId account) {
        jdbc.queryForList("SELECT 1 FROM account_balances WHERE account_id = ? FOR UPDATE", account.value());
    }

    /** Whether another connection is blocked by the transaction this thread has open. */
    private boolean someoneWaitsForThisTransaction() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted "
                        + "AND pg_backend_pid() = ANY (pg_blocking_pids(pid)))", Boolean.class));
    }

    /** Commits on a connection of its own while this thread's transaction stays open. */
    private void inAnotherTransaction(Runnable work) {
        try {
            threads.submit(work).get(30, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException("the competing transaction failed", failure);
        }
    }

    @SafeVarargs
    private <T> List<T> together(Callable<T>... writers) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> running = new ArrayList<>();
        for (Callable<T> work : writers) {
            running.add(threads.submit(() -> {
                start.await();
                return work.call();
            }));
        }
        start.countDown();
        List<T> results = new ArrayList<>();
        for (Future<T> future : running) {
            results.add(future.get(60, TimeUnit.SECONDS));
        }
        return results;
    }

    private static int repeat(int times, Runnable work) {
        for (int i = 0; i < times; i++) {
            work.run();
        }
        return times;
    }

    private static void await(String what, Callable<Boolean> condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        try {
            while (!condition.call()) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("gave up waiting for " + what);
                }
                Thread.sleep(5);
            }
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("interrupted while waiting for " + what, failure);
        }
    }

    private long posted(AccountId account) {
        return jdbc.queryForObject("SELECT posted FROM account_balances WHERE account_id = ?", Long.class,
                account.value());
    }

    private int transfersOf(Books books) {
        return jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE merchant_id = ? AND type = 'TRANSFER'",
                Integer.class, books.merchant.value());
    }

    private record Books(MerchantId merchant, JooqLedgerService ledger, TransactionHelper transactions,
                         ConcurrencyRetryPolicy retryPolicy, AccountId a, AccountId b, SimpleMeterRegistry metrics) {

        AccountId account(String code, AccountType type) {
            return LockingStrategiesIT.account(ledger, code, type);
        }

        double retries() {
            return metrics.counter("ledgerline.concurrency.retries").count();
        }
    }
}
