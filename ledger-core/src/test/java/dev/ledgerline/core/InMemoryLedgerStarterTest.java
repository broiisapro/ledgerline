package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.PostResult.Posted;
import dev.ledgerline.core.PostResult.Rejected;
import dev.ledgerline.core.fixtures.LedgerFixtures;
import dev.ledgerline.core.fixtures.LedgerFixtures.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The starter test for the in-memory reference ledger: balanced posts, every rejection path the
 * issue names, reversals, and a trial balance that nets to zero.
 */
class InMemoryLedgerStarterTest {

    private static final Instant START = Instant.parse("2026-10-17T12:00:00Z");

    private final MutableClock clock = LedgerFixtures.mutableClock(START);
    private final AtomicLong accountSequence = new AtomicLong();
    private final AtomicLong entrySequence = new AtomicLong();
    private final InMemoryLedger ledger = new InMemoryLedger(clock,
            () -> LedgerFixtures.accountId(accountSequence.incrementAndGet()),
            () -> LedgerFixtures.entryId(entrySequence.incrementAndGet()));

    private Account merchant;
    private Account receivable;
    private Account feeRevenue;
    private Account cash;
    private Account equity;

    @BeforeEach
    void createTheChartOfAccounts() {
        merchant = ledger.createAccount(new NewAccount("merchant_balance", AccountType.LIABILITY,
                CurrencyCode.CAD, "Merchant balance"));
        receivable = ledger.createAccount(new NewAccount("processor_receivable", AccountType.ASSET,
                CurrencyCode.CAD, "Processor receivable"));
        feeRevenue = ledger.createAccount(new NewAccount("fee_revenue", AccountType.REVENUE,
                CurrencyCode.CAD, "Fee revenue"));
        cash = ledger.createAccount(new NewAccount("cash", AccountType.ASSET, CurrencyCode.CAD, "Cash"));
        equity = ledger.createAccount(new NewAccount("platform_equity", AccountType.EQUITY,
                CurrencyCode.CAD, "Platform equity"));
    }

    private void fundCash(long amountMinor) {
        PostResult result = ledger.post(new EntryRequest(EntryType.OPENING, "opening balance", List.of(
                new PostingRequest(cash.id(), amountMinor, CurrencyCode.CAD, Layer.POSTED),
                new PostingRequest(equity.id(), Math.negateExact(amountMinor), CurrencyCode.CAD, Layer.POSTED))));
        assertInstanceOf(Posted.class, result);
    }

    private static EntryRequest capture(Account merchant, Account receivable, Account feeRevenue, long gross,
                                        long fee) {
        return new EntryRequest(EntryType.PAYMENT_CAPTURE, "capture", List.of(
                new PostingRequest(receivable.id(), gross, CurrencyCode.CAD, Layer.PENDING),
                new PostingRequest(merchant.id(), Math.negateExact(gross - fee), CurrencyCode.CAD, Layer.PENDING),
                new PostingRequest(feeRevenue.id(), Math.negateExact(fee), CurrencyCode.CAD, Layer.PENDING)));
    }

    @Test
    void balancedPostIsStoredAndMovesBalances() {
        Posted posted = assertInstanceOf(Posted.class, ledger.post(capture(merchant, receivable, feeRevenue,
                10_000, 300)));

        assertEquals(EntryType.PAYMENT_CAPTURE, posted.entry().type());
        assertEquals(3, posted.entry().postings().size());
        assertTrue(posted.entry().balanced());
        assertFalse(posted.overdrawnByForcedEntry());
        assertEquals(START, posted.entry().effectiveAt());
        assertEquals(START, posted.entry().createdAt());

        Balances merchantBalances = ledger.balances(merchant.id());
        assertEquals(0, merchantBalances.posted(), "a capture sits in the PENDING layer");
        assertEquals(9_700, merchantBalances.pending());
        assertEquals(0, merchantBalances.available(), "pending funds only become available at settlement");

        Balances receivableBalances = ledger.balances(receivable.id());
        assertEquals(10_000, receivableBalances.pending());
        assertEquals(1L, merchantBalances.version());
    }

    @Test
    void unbalancedEntryIsRejected() {
        Rejected rejected = assertInstanceOf(Rejected.class, ledger.post(new EntryRequest(EntryType.TRANSFER,
                "unbalanced", List.of(
                        new PostingRequest(receivable.id(), 100, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(merchant.id(), -50, CurrencyCode.CAD, Layer.POSTED)))));

        assertEquals(RejectionCode.UNBALANCED, rejected.code());
        assertTrue(ledger.entries(EntryQuery.firstPage(10), Cursor.NONE).items().isEmpty(),
                "a rejected entry must not be stored");
    }

    @Test
    void currencyMismatchIsRejected() {
        Account usdAccount = ledger.createAccount(new NewAccount("usd_cash", AccountType.ASSET,
                CurrencyCode.USD, "USD cash"));

        Rejected rejected = assertInstanceOf(Rejected.class, ledger.post(new EntryRequest(EntryType.TRANSFER,
                "wrong currency", List.of(
                        new PostingRequest(usdAccount.id(), 100, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(cash.id(), -100, CurrencyCode.CAD, Layer.POSTED)))));

        assertEquals(RejectionCode.CURRENCY_MISMATCH, rejected.code());
    }

    @Test
    void zeroAmountIsRejected() {
        Rejected rejected = assertInstanceOf(Rejected.class, ledger.post(new EntryRequest(EntryType.TRANSFER,
                "zero", List.of(
                        new PostingRequest(cash.id(), 0, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(equity.id(), 0, CurrencyCode.CAD, Layer.POSTED)))));

        assertEquals(RejectionCode.ZERO_AMOUNT, rejected.code());
    }

    @Test
    void unknownAccountIsRejected() {
        Rejected rejected = assertInstanceOf(Rejected.class, ledger.post(new EntryRequest(EntryType.TRANSFER,
                "unknown", List.of(
                        new PostingRequest(LedgerFixtures.accountId(4242), 100, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(cash.id(), -100, CurrencyCode.CAD, Layer.POSTED)))));

        assertEquals(RejectionCode.UNKNOWN_ACCOUNT, rejected.code());
    }

    @Test
    void reversalTwiceIsRejected() {
        fundCash(100_000);
        Posted original = assertInstanceOf(Posted.class, ledger.post(
                LedgerFixtures.transfer(cash.id(), receivable.id(), 25_000, CurrencyCode.CAD, Layer.POSTED)));
        long receivableBefore = ledger.balances(receivable.id()).posted();

        Posted reversal = assertInstanceOf(Posted.class, ledger.reverse(original.entry().id(), "customer refunded"));
        assertEquals(EntryType.REVERSAL, reversal.entry().type());
        assertEquals(Optional.of(original.entry().id()), reversal.entry().reverses());
        assertEquals("customer refunded", reversal.entry().reversalReason());
        for (int i = 0; i < original.entry().postings().size(); i++) {
            Posting before = original.entry().postings().get(i);
            Posting after = reversal.entry().postings().get(i);
            assertEquals(before.accountId(), after.accountId());
            assertEquals(before.layer(), after.layer());
            assertEquals(-before.amountMinor(), after.amountMinor(), "the reversal negates every posting");
        }
        assertEquals(receivableBefore - 25_000, ledger.balances(receivable.id()).posted(),
                "the reversal must undo the original entry");

        Rejected second = assertInstanceOf(Rejected.class, ledger.reverse(original.entry().id(), "again"));
        assertEquals(RejectionCode.ALREADY_REVERSED, second.code());
        assertEquals(3, ledger.entries(EntryQuery.firstPage(10), Cursor.NONE).items().size(),
                "opening, transfer and reversal; the rejected second reversal stores nothing");
    }

    @Test
    void reversalNeedsAReasonAndAKnownEntry() {
        fundCash(1_000);
        PostResult posted = ledger.post(
                LedgerFixtures.transfer(cash.id(), receivable.id(), 100, CurrencyCode.CAD, Layer.POSTED));
        EntryId id = ((Posted) posted).entry().id();

        assertThrows(IllegalArgumentException.class, () -> ledger.reverse(id, " "));
        assertThrows(IllegalArgumentException.class, () -> ledger.reverse(id, null));
        assertThrows(IllegalArgumentException.class, () -> ledger.reverse(LedgerFixtures.entryId(999), "why"));
    }

    @Test
    void insufficientFundsIsRejectedUnlessTheEntryTypeIsForced() {
        fundCash(1_000);

        Rejected rejected = assertInstanceOf(Rejected.class, ledger.post(new EntryRequest(EntryType.TRANSFER,
                "too much", List.of(
                        new PostingRequest(receivable.id(), 1_001, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(cash.id(), -1_001, CurrencyCode.CAD, Layer.POSTED)))));
        assertEquals(RejectionCode.INSUFFICIENT_FUNDS, rejected.code());
        assertTrue(rejected.detail().contains("cash"), rejected.detail());

        Posted forced = assertInstanceOf(Posted.class, ledger.post(new EntryRequest(EntryType.DISPUTE_DEBIT,
                "chargeback", List.of(
                        new PostingRequest(merchant.id(), 5_000, CurrencyCode.CAD, Layer.POSTED),
                        new PostingRequest(receivable.id(), -5_000, CurrencyCode.CAD, Layer.POSTED)))));
        assertTrue(forced.overdrawnByForcedEntry(), "the overdraw must be flagged on the response");
        assertEquals(-5_000, ledger.balances(merchant.id()).posted(),
                "a forced debit can leave a credit-normal account on the wrong side");
    }

    @Test
    void anOverdraftLimitAllowsABalanceToGoNegative() {
        Account spend = ledger.createAccount(new NewAccount("spend", AccountType.ASSET, CurrencyCode.CAD,
                "Spend", 2_000, Map.of()));

        Posted posted = assertInstanceOf(Posted.class, ledger.post(LedgerFixtures.transfer(spend.id(), receivable.id(),
                1_500, CurrencyCode.CAD, Layer.POSTED)));
        assertFalse(posted.overdrawnByForcedEntry());
        assertEquals(-1_500, ledger.balances(spend.id()).posted());

        Rejected tooFar = assertInstanceOf(Rejected.class, ledger.post(LedgerFixtures.transfer(spend.id(),
                receivable.id(), 600, CurrencyCode.CAD, Layer.POSTED)));
        assertEquals(RejectionCode.INSUFFICIENT_FUNDS, tooFar.code());
    }

    @Test
    void trialBalanceNetsToZeroAcrossCurrenciesAndLayers() {
        Account usdCash = ledger.createAccount(new NewAccount("usd_cash", AccountType.ASSET, CurrencyCode.USD,
                "USD cash"));
        Account usdEquity = ledger.createAccount(new NewAccount("usd_equity", AccountType.EQUITY, CurrencyCode.USD,
                "USD equity"));

        fundCash(100_000);
        ledger.post(capture(merchant, receivable, feeRevenue, 10_000, 300));
        ledger.post(LedgerFixtures.transfer(cash.id(), receivable.id(), 25_000, CurrencyCode.CAD, Layer.POSTED));
        ledger.post(new EntryRequest(EntryType.OPENING, "usd opening", List.of(
                new PostingRequest(usdCash.id(), 5_000, CurrencyCode.USD, Layer.POSTED),
                new PostingRequest(usdEquity.id(), -5_000, CurrencyCode.USD, Layer.POSTED))));

        TrialBalance trialBalance = ledger.trialBalance(Optional.empty());

        assertTrue(trialBalance.balanced(), "every currency and layer must net to zero");
        assertEquals(Totals.of(125_000, 125_000), trialBalance.totals(CurrencyCode.CAD, Layer.POSTED));
        assertEquals(Totals.of(10_000, 10_000), trialBalance.totals(CurrencyCode.CAD, Layer.PENDING));
        assertEquals(Totals.of(5_000, 5_000), trialBalance.totals(CurrencyCode.USD, Layer.POSTED));
        assertTrue(trialBalance.totals(CurrencyCode.USD, Layer.PENDING).isZero());
        assertEquals(0, trialBalance.totals(CurrencyCode.CAD, Layer.POSTED).net());
    }

    @Test
    void integrityIsVerifiedAfterEveryWrite() {
        fundCash(100_000);
        Posted transfer = assertInstanceOf(Posted.class, ledger.post(
                LedgerFixtures.transfer(cash.id(), receivable.id(), 25_000, CurrencyCode.CAD, Layer.POSTED)));
        ledger.post(capture(merchant, receivable, feeRevenue, 10_000, 300));
        ledger.reverse(transfer.entry().id(), "undo");

        IntegrityReport report = ledger.verifyIntegrity();

        assertTrue(report.ok(), () -> "projection drifted: " + report.projectionMismatches());
        assertEquals(5, report.accountsChecked());
        assertEquals(4, report.entriesChecked());
        assertTrue(report.unbalancedEntries().isEmpty());
    }

    @Test
    void entriesArePagedWithACursor() {
        fundCash(1_000);
        for (int i = 0; i < 4; i++) {
            clock.advance(Duration.ofSeconds(1));
            ledger.post(LedgerFixtures.transfer(cash.id(), receivable.id(), 10, CurrencyCode.CAD, Layer.POSTED));
        }

        Page<JournalEntry> first = ledger.entries(EntryQuery.firstPage(2), Cursor.NONE);
        assertEquals(2, first.items().size());
        assertTrue(first.hasMore());
        assertEquals(LedgerFixtures.entryId(5).value(), first.items().getFirst().id().value(),
                "entries come back newest first");

        Page<JournalEntry> second = ledger.entries(EntryQuery.firstPage(2), first.next().orElseThrow());
        assertEquals(2, second.items().size());
        assertTrue(second.hasMore());

        Page<JournalEntry> third = ledger.entries(EntryQuery.firstPage(2), second.next().orElseThrow());
        assertEquals(1, third.items().size());
        assertFalse(third.hasMore(), "the last page carries no cursor");
        assertThrows(IllegalArgumentException.class,
                () -> ledger.entries(EntryQuery.firstPage(2), Cursor.of(LedgerFixtures.entryId(99).value())));
    }

    @Test
    void entriesCanBeFilteredByAccountTypeAndSearch() {
        fundCash(1_000);
        ledger.post(capture(merchant, receivable, feeRevenue, 10_000, 300));
        EntryId transferId = ((Posted) ledger.post(
                LedgerFixtures.transfer(cash.id(), receivable.id(), 10, CurrencyCode.CAD, Layer.POSTED)))
                .entry().id();

        EntryQuery byAccount = new EntryQuery(Optional.of(merchant.id()), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), 10);
        assertEquals(1, ledger.entries(byAccount, Cursor.NONE).items().size());

        EntryQuery byType = new EntryQuery(Optional.empty(), Optional.of(EntryType.TRANSFER), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), 10);
        assertEquals(1, ledger.entries(byType, Cursor.NONE).items().size());

        EntryQuery bySearch = new EntryQuery(Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.of(transferId.value()), 10);
        assertEquals(1, ledger.entries(bySearch, Cursor.NONE).items().size());
    }

    @Test
    void effectiveTimeIsMonotoneEvenWhenTheClockMovesBackwards() {
        fundCash(1_000);
        Instant first = ((Posted) ledger.post(
                LedgerFixtures.transfer(cash.id(), receivable.id(), 10, CurrencyCode.CAD, Layer.POSTED)))
                .entry().effectiveAt();

        clock.advance(Duration.ofHours(1));
        Instant second = ((Posted) ledger.post(
                LedgerFixtures.transfer(cash.id(), receivable.id(), 10, CurrencyCode.CAD, Layer.POSTED)))
                .entry().effectiveAt();
        assertTrue(second.isAfter(first));

        clock.set(START);
        Instant third = ((Posted) ledger.post(
                LedgerFixtures.transfer(cash.id(), receivable.id(), 10, CurrencyCode.CAD, Layer.POSTED)))
                .entry().effectiveAt();
        assertFalse(third.isBefore(second),
                "an account's history never moves backwards: effective_at is max(now, last effective_at of "
                        + "the touched accounts)");
        assertTrue(second.isAfter(first), "with a clock that moves forward, so does effective_at");
    }

    @Test
    void pointInTimeBalancesCountEntriesAtTheBoundary() {
        fundCash(1_000);
        clock.advance(Duration.ofMinutes(1));
        ledger.post(LedgerFixtures.transfer(cash.id(), receivable.id(), 100, CurrencyCode.CAD, Layer.POSTED));
        Instant boundary = clock.instant();

        clock.advance(Duration.ofMinutes(5));
        ledger.post(LedgerFixtures.transfer(cash.id(), receivable.id(), 400, CurrencyCode.CAD, Layer.POSTED));

        assertEquals(500, ledger.balances(cash.id()).posted());
        assertEquals(900, ledger.balancesAsOf(cash.id(), boundary).posted(),
                "an entry whose effective_at equals as_of is included (inclusive boundary)");
        assertEquals(1_000, ledger.balancesAsOf(cash.id(), START).posted(),
                "an earlier instant only sees the opening entry");
        assertEquals(500, ledger.balancesAsOf(cash.id(), clock.instant()).posted());
    }

    @Test
    void createAccountRejectsADuplicateCodeAndCurrency() {
        assertThrows(IllegalArgumentException.class, () -> ledger.createAccount(new NewAccount("cash",
                AccountType.ASSET, CurrencyCode.CAD, "Cash again")));
        assertThrows(IllegalArgumentException.class, () -> ledger.createAccount(new NewAccount("cash",
                AccountType.ASSET, CurrencyCode.CAD, "Cash in another currency", -1, Map.of())));
    }

    @Test
    void accountsCarryTheirNormalSideAndOverdraftLimit() {
        assertEquals(NormalSide.CREDIT, merchant.normalSide());
        assertEquals(NormalSide.DEBIT, cash.normalSide());
        assertEquals(NormalSide.CREDIT, feeRevenue.normalSide());
        assertEquals("credit", merchant.normalSide().wireName());
        assertEquals("debit", NormalSide.DEBIT.wireName());
        assertEquals(Money.of(0, CurrencyCode.CAD), cash.overdraftLimit());
        assertThrows(IllegalArgumentException.class,
                () -> ledger.balances(LedgerFixtures.accountId(777)));
    }
}
