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
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The expired-hold release of FR-1.5: a hold whose {@code expires_at} has passed is released by the
 * scheduler within its window, the account's available balance is restored, and the hold's money
 * ends in the journal as a HOLD_RELEASE entry.
 *
 * <p>The hold is placed with an {@code expires_at} the injected clock has already passed, so the
 * test moves no time and waits for no real expiry; Awaitility only polls for the scheduler's next
 * tick. The scheduler runs in the shared application context, which is exactly what the contract
 * promises.
 */
class HoldExpiryIT extends PostgresIT {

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
                new PostingRequest(reserve.id(), 1000, CurrencyCode.CAD, Layer.POSTED),
                new PostingRequest(equity.id(), -1000, CurrencyCode.CAD, Layer.POSTED))));
    }

    @Test
    void anExpiredHoldIsReleasedByTheSchedulerAndRestoresAvailable() {
        Instant expired = clock.instant().minusSeconds(1);
        Hold hold = holds.place(merchant, reserve.id(), 400, CurrencyCode.CAD, Optional.of(expired),
                "already expired");
        assertEquals(HoldState.ACTIVE, hold.state());
        assertEquals(600L, ledgers.forMerchant(merchant).balances(reserve.id()).available());

        await().atMost(15, TimeUnit.SECONDS).pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> holds.find(merchant, hold.id()).orElseThrow().state() == HoldState.EXPIRED);

        Hold released = holds.find(merchant, hold.id()).orElseThrow();
        assertTrue(released.releaseEntryId().isPresent(), "the release entry is linked");
        assertTrue(released.releasedAt().isPresent(), "the release instant is recorded");
        assertEquals(1000L, ledgers.forMerchant(merchant).balances(reserve.id()).available(),
                "the encumbrance is gone");
        assertEquals(0L, jdbc.queryForObject(
                "select encumbered from account_balances where account_id = ?", Long.class, reserve.id().value()));
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from journal_entries where reverses_entry_id = ?",
                Integer.class, hold.entryId().value()), "exactly one release entry per hold");
        ProjectionConsistency.assertMatches(jdbc, merchant);
    }

    @Test
    void aHoldWithoutExpiryIsNeverReleasedByTheScheduler() {
        Hold hold = holds.place(merchant, reserve.id(), 400, CurrencyCode.CAD, Optional.empty(), "no expiry");

        // the condition must hold across at least one scheduler tick, so an absent expiry cannot be
        // mistaken for a scheduler that has not run yet
        await().during(3, TimeUnit.SECONDS).atMost(6, TimeUnit.SECONDS)
                .until(() -> holds.find(merchant, hold.id()).orElseThrow().state() == HoldState.ACTIVE);
    }
}
