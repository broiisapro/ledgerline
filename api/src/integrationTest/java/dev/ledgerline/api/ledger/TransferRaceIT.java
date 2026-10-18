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
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The lost-update / double-spend race of FR-1.26:
 * {@code hundredThreadsConserveMoneyAndNeverOverdraw}. One hundred threads run two hundred
 * transfers each among ten accounts, two of them deliberately hot, against real PostgreSQL.
 *
 * <p>The assertions are invariants, not success counts: money is conserved per currency, no
 * account's available balance ever ends below its limit, each success committed exactly one entry,
 * and every projection row equals the sums recomputed from the raw postings. Removing the
 * {@code AND version = ?} predicate from the projection update makes the guard's stale reads count
 * twice and fails the no-overdraw assertion, which is the classic bug this test exists to catch.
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
    private JdbcTemplate jdbc;

    @Test
    void hundredThreadsConserveMoneyAndNeverOverdraw() throws Exception {
        MerchantId merchant = ids.merchantId();
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(), "transfer race");
        JooqLedgerService ledger = new JooqLedgerService(dsl, writer, Clock.systemUTC(), retryPolicy,
                transactions, ids, metrics).forMerchant(merchant);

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
        assertEquals(successes, new HashSet<>(committedEntries).size(), "each success has exactly one entry");
        assertEquals(successes, jdbc.queryForObject("select count(*) from journal_entries where merchant_id = ? "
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
}
