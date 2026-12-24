package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.RejectionCode;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The lost-update / double-spend race of FR-1.26:
 * {@code hundredThreadsConserveMoneyAndNeverOverdraw}. A forced interleaving first, then one hundred
 * threads running two hundred transfers each among ten accounts, two of them deliberately hot,
 * against real PostgreSQL.
 *
 * <p>The forced interleaving is what makes the classic bug detectable every time: a
 * {@link ProjectionWriteSeam} holds the first two writers that touch one account after both have
 * read its projection and before either writes, so the two transactions provably carry the same
 * {@code version} into the conditional update. Under the pessimistic strategy the second writer
 * can't read yet, so the first is held until the second is queued for its lock. The hot account holds exactly one transfer's worth
 * more than a single transfer spends, so exactly one of the two may commit; the loser must come
 * back through the retry policy, re-read the reduced balance and be rejected. Removing the
 * {@code AND version = ?} predicate lets both commit and fails at that assertion on every run.
 *
 * <p>The assertions are invariants, not success counts: money is conserved per currency, no
 * account's available balance ever ends below its limit, each success committed exactly one entry,
 * and every projection row equals the sums recomputed from the raw postings.
 */
class TransferRaceIT extends PostgresIT {

    private static final CurrencyCode CAD = CurrencyCode.CAD;
    private static final int THREADS = 100;
    private static final int TRANSFERS_PER_THREAD = 200;
    private static final int ACCOUNTS = 10;
    private static final int HOT_ACCOUNTS = 2;
    private static final long HOT_FUNDING = 1_000L;
    private static final long COLD_FUNDING = 20_000L;
    private static final long FUNDED_TOTAL = HOT_ACCOUNTS * HOT_FUNDING + (ACCOUNTS - HOT_ACCOUNTS) * COLD_FUNDING;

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

    @Test
    void hundredThreadsConserveMoneyAndNeverOverdraw() throws Exception {
        MerchantId merchant = ids.merchantId();
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(), "transfer race");
        ForcedInterleaving interleaving = new ForcedInterleaving(strategy, jdbc);
        JooqLedgerService ledger = new JooqLedgerService(dsl, writer, Clock.systemUTC(), retryPolicy,
                transactions, ids, metrics, strategy, interleaving, null).forMerchant(merchant);

        List<AccountId> accounts = new ArrayList<>();
        List<Long> funding = new ArrayList<>();
        for (int i = 0; i < ACCOUNTS; i++) {
            Account account = ledger.createAccount(new NewAccount("race_" + i, AccountType.ASSET, CAD,
                    "race account " + i));
            accounts.add(account.id());
            funding.add(i < HOT_ACCOUNTS ? HOT_FUNDING : COLD_FUNDING);
        }
        Account opening = ledger.createAccount(new NewAccount("opening_equity", AccountType.EQUITY, CAD,
                "opening equity"));

        List<PostingRequest> fundingPostings = new ArrayList<>();
        for (int i = 0; i < ACCOUNTS; i++) {
            fundingPostings.add(new PostingRequest(accounts.get(i), funding.get(i), CAD, Layer.POSTED));
        }
        fundingPostings.add(new PostingRequest(opening.id(), -FUNDED_TOTAL, CAD, Layer.POSTED));
        assertInstanceOf(PostResult.Posted.class,
                ledger.post(new EntryRequest(EntryType.OPENING, "race funding", fundingPostings)));

        EntryId forced = assertTwoWritersCannotBothSpendTheSameBalance(ledger, interleaving,
                accounts.getFirst(), accounts.get(1));

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ThreadOutcome>> futures = new ArrayList<>();
        for (int thread = 0; thread < THREADS; thread++) {
            futures.add(pool.submit(() -> {
                start.await();
                return runTransfers(ledger, accounts);
            }));
        }
        start.countDown();
        pool.shutdown();

        List<EntryId> committedEntries = new ArrayList<>();
        int successes = 0;
        int insufficient = 0;
        int conflicts = 0;
        List<String> unexpected = new ArrayList<>();
        for (Future<ThreadOutcome> future : futures) {
            ThreadOutcome outcome = future.get(15, TimeUnit.MINUTES);
            successes += outcome.entries.size();
            committedEntries.addAll(outcome.entries);
            insufficient += outcome.insufficient;
            conflicts += outcome.conflicts;
            unexpected.addAll(outcome.unexpected);
        }

        assertTrue(unexpected.isEmpty(), "failures may only be insufficient_funds or concurrency_conflict: "
                + unexpected);
        assertEquals(THREADS * TRANSFERS_PER_THREAD, successes + insufficient + conflicts,
                "every transfer either committed, was rejected by the guard, or lost the retry race");
        assertTrue(successes > 0, "at least some transfers must commit");
        assertTrue(insufficient > 0, "the guard must reject transfers once the hot accounts are drained");
        committedEntries.add(forced);
        assertEquals(successes + 1, new HashSet<>(committedEntries).size(),
                "each success, including the forced interleaving's one, has exactly one entry");
        assertEquals(successes + 1, jdbc.queryForObject("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'TRANSFER'", Integer.class, merchant.value()));

        List<Map<String, Object>> projections = jdbc.queryForList(
                "select b.account_id, b.posted, b.pending_delta, b.encumbered, "
                        + "coalesce(sum(case when p.layer = 'POSTED' then p.amount_minor end), 0) as recomputed_posted, "
                        + "coalesce(sum(case when p.layer = 'PENDING' then p.amount_minor end), 0) as recomputed_pending, "
                        + "coalesce(sum(case when p.layer = 'ENCUMBERED' then p.amount_minor end), 0) "
                        + "as recomputed_encumbered "
                        + "from account_balances b "
                        + "join accounts a on a.id = b.account_id "
                        + "left join postings p on p.account_id = b.account_id "
                        + "where a.merchant_id = ? "
                        + "group by b.account_id, b.posted, b.pending_delta, b.encumbered",
                merchant.value());

        long allAccountsPosted = 0;
        long transferAccountsPosted = 0;
        Set<String> transferAccounts = new HashSet<>(accounts.stream().map(AccountId::value).toList());
        for (Map<String, Object> row : projections) {
            String accountId = (String) row.get("account_id");
            assertEquals(((Number) row.get("posted")).longValue(), ((Number) row.get("recomputed_posted")).longValue(),
                    "posted projection for " + accountId);
            assertEquals(((Number) row.get("pending_delta")).longValue(),
                    ((Number) row.get("recomputed_pending")).longValue(), "pending projection for " + accountId);
            assertEquals(((Number) row.get("encumbered")).longValue(),
                    ((Number) row.get("recomputed_encumbered")).longValue(),
                    "encumbered projection for " + accountId);

            long posted = ((Number) row.get("posted")).longValue();
            allAccountsPosted += posted;
            if (transferAccounts.contains(accountId)) {
                transferAccountsPosted += posted;
                assertEquals(0L, ((Number) row.get("encumbered")).longValue(),
                        "the race only uses POSTED-layer entries");
                assertTrue(posted >= 0, "account " + accountId + " went below its overdraft limit: " + posted);
            }
        }

        assertEquals(ACCOUNTS + 1, projections.size(), "every account of the merchant has a projection row");
        assertEquals(0L, allAccountsPosted, "the books balance: every posting has an equal and opposite posting");
        assertEquals(FUNDED_TOTAL, transferAccountsPosted, "money is conserved across the ten accounts");
    }

    /**
     * The deterministic lost update of FR-1.17. The source holds {@link #HOT_FUNDING} (1000) and
     * each transfer spends 800: either alone leaves 200, both together would leave -600. The seam
     * guarantees that the two overlap, so one wins and the other ends in
     * {@code INSUFFICIENT_FUNDS}, after a retry or after waiting for the lock. Without the
     * strategy's protection both commit.
     *
     * @return the id of the one entry that committed
     */
    private static EntryId assertTwoWritersCannotBothSpendTheSameBalance(JooqLedgerService ledger,
            ForcedInterleaving interleaving, AccountId source, AccountId target) throws Exception {
        interleaving.arm(source);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<PostResult>> futures = new ArrayList<>();
            for (int writer = 0; writer < 2; writer++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return ledger.post(new EntryRequest(EntryType.TRANSFER, "forced interleaving", List.of(
                            new PostingRequest(target, 800, CAD, Layer.POSTED),
                            new PostingRequest(source, -800, CAD, Layer.POSTED))));
                }));
            }
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            EntryId committed = null;
            for (Future<PostResult> future : futures) {
                PostResult result = future.get(2, TimeUnit.MINUTES);
                if (result instanceof PostResult.Posted posted) {
                    outcomes.add("posted");
                    committed = posted.entry().id();
                } else if (result instanceof PostResult.Rejected rejected) {
                    outcomes.add("rejected:" + rejected.code());
                } else {
                    outcomes.add(String.valueOf(result));
                }
            }

            assertEquals(1, outcomes.stream().filter("posted"::equals).count(),
                    "two writers that read the same version must not both commit: " + outcomes);
            assertEquals(1, outcomes.stream().filter(("rejected:" + RejectionCode.INSUFFICIENT_FUNDS)::equals)
                    .count(), "the loser re-reads the reduced balance and is rejected: " + outcomes);
            assertEquals(HOT_FUNDING - 800, ledger.balances(source).posted(),
                    "the source keeps exactly one transfer's worth");
            return committed;
        } finally {
            interleaving.disarm();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "the interleaving threads must stop");
        }
    }

    private static ThreadOutcome runTransfers(JooqLedgerService ledger, List<AccountId> accounts) {
        ThreadOutcome outcome = new ThreadOutcome();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int transfer = 0; transfer < TRANSFERS_PER_THREAD; transfer++) {
            int from = random.nextInt(100) < 70
                    ? random.nextInt(HOT_ACCOUNTS)
                    : HOT_ACCOUNTS + random.nextInt(ACCOUNTS - HOT_ACCOUNTS);
            int to = random.nextInt(ACCOUNTS);
            while (to == from) {
                to = random.nextInt(ACCOUNTS);
            }
            long amount = 1 + random.nextInt(1_000);
            EntryRequest request = new EntryRequest(EntryType.TRANSFER, "race transfer", List.of(
                    new PostingRequest(accounts.get(to), amount, CAD, Layer.POSTED),
                    new PostingRequest(accounts.get(from), -amount, CAD, Layer.POSTED)));
            try {
                PostResult result = ledger.post(request);
                if (result instanceof PostResult.Posted posted) {
                    if (posted.entry().postings().size() != 2) {
                        outcome.unexpected.add("a transfer entry with " + posted.entry().postings().size()
                                + " postings");
                    }
                    outcome.entries.add(posted.entry().id());
                } else if (result instanceof PostResult.Rejected rejected) {
                    if (rejected.code() == RejectionCode.INSUFFICIENT_FUNDS) {
                        outcome.insufficient++;
                    } else {
                        outcome.unexpected.add("rejection " + rejected.code() + ": " + rejected.detail());
                    }
                } else {
                    outcome.unexpected.add("unknown result " + result);
                }
            } catch (ConcurrencyConflictException conflict) {
                outcome.conflicts++;
            } catch (RuntimeException failure) {
                outcome.unexpected.add(failure.toString());
            }
        }
        return outcome;
    }

    private static final class ThreadOutcome {
        private final List<EntryId> entries = new ArrayList<>();
        private final List<String> unexpected = new ArrayList<>();
        private int insufficient;
        private int conflicts;
    }

    /**
     * The test side of {@link ProjectionWriteSeam}: the first two writers that touch the armed
     * account stop after their read and wait until both have arrived, so both carry the same
     * {@code account_balances.version} into the conditional update. Only under the pessimistic
     * strategy may the first go on earlier: once the second is waiting for its row lock. Every
     * later writer passes straight through, and {@link #disarm()} makes the hook inert for the
     * stress phase.
     */
    private static final class ForcedInterleaving implements ProjectionWriteSeam {

        private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

        private final ConcurrencyStrategy strategy;
        private final JdbcTemplate jdbc;
        private final AtomicReference<AccountId> watched = new AtomicReference<>();
        private final AtomicInteger arrivals = new AtomicInteger();
        private final CountDownLatch bothRead = new CountDownLatch(2);

        ForcedInterleaving(ConcurrencyStrategy strategy, JdbcTemplate jdbc) {
            this.strategy = strategy;
            this.jdbc = jdbc;
        }

        void arm(AccountId account) {
            watched.set(account);
            arrivals.set(0);
        }

        void disarm() {
            watched.set(null);
        }

        @Override
        public void afterProjectionRead(List<AccountId> accounts) {
            AccountId account = watched.get();
            if (account == null || !accounts.contains(account) || arrivals.getAndIncrement() >= 2) {
                return;
            }
            bothRead.countDown();
            try {
                long deadline = System.nanoTime() + TIMEOUT_NANOS;
                while (!bothRead.await(5, TimeUnit.MILLISECONDS) && !theOtherWaitsForOurLock()) {
                    if (System.nanoTime() > deadline) {
                        throw new IllegalStateException(
                                "only one writer reached the projection seam; the forced interleaving needs two");
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while forcing the lost-update interleaving",
                        interrupted);
            }
        }

        /** Runs on the connection of the transaction that is held at the seam. */
        private boolean theOtherWaitsForOurLock() {
            return strategy == ConcurrencyStrategy.PESSIMISTIC && Boolean.TRUE.equals(jdbc.queryForObject(
                    "select exists (select 1 from pg_locks where not granted "
                            + "and pg_backend_pid() = any (pg_blocking_pids(pid)))", Boolean.class));
        }
    }
}
