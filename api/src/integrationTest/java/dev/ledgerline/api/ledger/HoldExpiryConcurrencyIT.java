package dev.ledgerline.api.ledger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostingRequest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Two release runs racing over the same expired holds (FR-1.5, FR-1.26's shape): the
 * {@code FOR UPDATE SKIP LOCKED} claim must partition them, so every hold is released exactly once
 * and the journal never holds two release entries for the same hold.
 *
 * <p>The scheduler may also claim some of the holds while the two calls race — that is one more
 * claimant for the same invariant, not a different outcome.
 */
class HoldExpiryConcurrencyIT extends PostgresIT {

    private static final int HOLDS = 8;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerHolds holds;

    @Autowired
    private Clock clock;

    @Autowired
    private JdbcTemplate jdbc;

    private MerchantId merchant;
    private Account reserve;

    @BeforeEach
    void setUp() {
        merchant = AuthTestSupport.from(context).newMerchant(CurrencyCode.CAD).merchantId();
        reserve = ledgers.forMerchant(merchant).createAccount(new NewAccount("reserve", AccountType.ASSET,
                CurrencyCode.CAD, "reserve"));
        Account equity = ledgers.forMerchant(merchant).createAccount(new NewAccount("opening_equity",
                AccountType.EQUITY, CurrencyCode.CAD, "equity"));
        ledgers.forMerchant(merchant).post(new EntryRequest(EntryType.OPENING, "fund", List.of(
                new PostingRequest(reserve.id(), 10_000, CurrencyCode.CAD, Layer.POSTED),
                new PostingRequest(equity.id(), -10_000, CurrencyCode.CAD, Layer.POSTED))));
    }

    @Test
    void twoConcurrentReleaseRunsNeverDoubleRelease() throws Exception {
        List<Hold> placed = new ArrayList<>();
        for (int i = 0; i < HOLDS; i++) {
            placed.add(holds.place(merchant, reserve.id(), 100, CurrencyCode.CAD,
                    Optional.of(clock.instant().minusSeconds(1)), "already expired"));
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        int claimed;
        try {
            Future<Integer> first = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return holds.releaseExpired(HOLDS);
            });
            Future<Integer> second = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return holds.releaseExpired(HOLDS);
            });
            claimed = first.get(30, TimeUnit.SECONDS) + second.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertTrue(claimed <= HOLDS, "the two claims cannot overlap: " + claimed);

        // the scheduler keeps releasing the remainder; once every hold is expired, each must have
        // exactly one release entry, whichever claimant won it
        await().atMost(15, TimeUnit.SECONDS).pollInterval(100, TimeUnit.MILLISECONDS).until(() -> placed.stream()
                .allMatch(hold -> holds.find(merchant, hold.id()).orElseThrow().state() == HoldState.EXPIRED));

        for (Hold hold : placed) {
            Hold current = holds.find(merchant, hold.id()).orElseThrow();
            assertEquals(HoldState.EXPIRED, current.state());
            assertTrue(current.releaseEntryId().isPresent());
            assertEquals(1, jdbc.queryForObject("select count(*) from journal_entries where reverses_entry_id = ?",
                    Integer.class, hold.entryId().value()), "exactly one release entry for " + hold.id());
        }
        assertEquals(10_000L, ledgers.forMerchant(merchant).balances(reserve.id()).available());
        ProjectionConsistency.assertMatches(jdbc, merchant);
    }
}
