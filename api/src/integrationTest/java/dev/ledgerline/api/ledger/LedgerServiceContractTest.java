package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryQuery;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.IntegrityReport;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.RejectionCode;
import dev.ledgerline.core.Totals;
import dev.ledgerline.core.TrialBalance;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@link LedgerService} contract, run against every implementation: the in-memory reference
 * model and the Postgres engine must answer identically, method by method, or one of them is wrong
 * (FR-1.25's differential check starts here).
 *
 * <p>The suite only uses the port, so a new implementation joins by subclassing it. Each test starts
 * from an empty ledger — the Postgres subclass gives every test its own merchant.
 */
interface LedgerServiceContractTest {

    Instant START = Instant.parse("2026-10-17T12:00:00Z");
    CurrencyCode CAD = CurrencyCode.CAD;

    LedgerService ledger();

    TestClock clock();

    default Account account(String code, AccountType type) {
        return account(code, type, CAD, 0L);
    }

    default Account account(String code, AccountType type, CurrencyCode currency) {
        return account(code, type, currency, 0L);
    }

    default Account account(String code, AccountType type, long overdraftLimitMinor) {
        return account(code, type, CAD, overdraftLimitMinor);
    }

    private Account account(String code, AccountType type, CurrencyCode currency, long overdraftLimitMinor) {
        return ledger().createAccount(new NewAccount(code, type, currency, code, overdraftLimitMinor, Map.of()));
    }

    static EntryRequest transfer(AccountId from, AccountId to, long amountMinor) {
        return new EntryRequest(EntryType.TRANSFER, "transfer", List.of(
                new PostingRequest(to, amountMinor, CAD, Layer.POSTED),
                new PostingRequest(from, -amountMinor, CAD, Layer.POSTED)));
    }

    static EntryRequest opening(AccountId debit, AccountId credit, long amountMinor) {
        return new EntryRequest(EntryType.OPENING, "opening", List.of(
                new PostingRequest(debit, amountMinor, CAD, Layer.POSTED),
                new PostingRequest(credit, -amountMinor, CAD, Layer.POSTED)));
    }

    static JournalEntry posted(PostResult result) {
        return assertInstanceOf(PostResult.Posted.class, result).entry();
    }

    static RejectionCode rejected(PostResult result) {
        return assertInstanceOf(PostResult.Rejected.class, result).code();
    }

    @Test
    default void createAccountRoundTripsAndOpensAtVersionZero() {
        Account account = ledger().createAccount(new NewAccount("processor_receivable", AccountType.ASSET, CAD,
                "Processor receivable", 250L, Map.of("owner", "demo")));

        assertTrue(account.id().value().startsWith("acct_"), "the contract's id prefix");
        assertEquals("processor_receivable", account.code());
        assertEquals(AccountType.ASSET, account.type());
        assertEquals(CAD, account.currency());
        assertEquals("Processor receivable", account.name());
        assertEquals(250L, account.overdraftLimitMinor());
        assertEquals(Map.of("owner", "demo"), account.metadata());
        assertEquals(clock().instant(), account.createdAt());

        Balances balances = ledger().balances(account.id());
        assertEquals(0L, balances.posted());
        assertEquals(0L, balances.pending());
        assertEquals(0L, balances.available());
        assertEquals(0L, balances.version());
        assertEquals(clock().instant(), balances.asOf());
    }

    @Test
    default void postStoresTheEntryAndUpdatesTheProjection() {
        Account source = account("source", AccountType.ASSET);
        Account sink = account("sink", AccountType.ASSET);
        Account equity = account("opening_equity", AccountType.EQUITY);
        posted(ledger().post(opening(source.id(), equity.id(), 1000)));

        PostResult result = ledger().post(new EntryRequest(EntryType.TRANSFER, "Move 10.00 CAD", List.of(
                new PostingRequest(sink.id(), 250, CAD, Layer.POSTED),
                new PostingRequest(source.id(), -250, CAD, Layer.POSTED)), Optional.empty(),
                Map.of("trace", "t1")));

        JournalEntry entry = posted(result);
        assertTrue(entry.id().value().startsWith("je_"));
        assertEquals(EntryType.TRANSFER, entry.type());
        assertEquals("Move 10.00 CAD", entry.description());
        assertEquals(clock().instant(), entry.effectiveAt());
        assertEquals(clock().instant(), entry.createdAt());
        assertEquals(Optional.empty(), entry.reverses());
        assertEquals("", entry.reversalReason());
        assertFalse(entry.forced());
        assertEquals(Map.of("trace", "t1"), entry.metadata());
        assertEquals(2, entry.postings().size());
        assertEquals(sink.id(), entry.postings().getFirst().accountId());
        assertEquals(250L, entry.postings().getFirst().amountMinor());
        assertEquals(source.id(), entry.postings().getLast().accountId());
        assertEquals(-250L, entry.postings().getLast().amountMinor());
        assertTrue(entry.balanced());

        assertEquals(750L, ledger().balances(source.id()).posted());
        assertEquals(250L, ledger().balances(sink.id()).posted());
        assertEquals(2L, ledger().balances(source.id()).version());
        assertEquals(1L, ledger().balances(sink.id()).version());
    }

    @Test
    default void postRejectsUnbalancedZeroMismatchedAndUnknownPostings() {
        Account own = account("own", AccountType.ASSET);
        Account usd = account("usd", AccountType.ASSET, CurrencyCode.USD);
        AccountId missing = new AccountId("acct_" + "z".repeat(26));

        assertEquals(RejectionCode.UNBALANCED, rejected(ledger().post(new EntryRequest(EntryType.TRANSFER,
                "unbalanced", List.of(new PostingRequest(own.id(), 10, CAD, Layer.POSTED),
                new PostingRequest(own.id(), -9, CAD, Layer.POSTED))))));
        assertEquals(RejectionCode.UNBALANCED, rejected(ledger().post(new EntryRequest(EntryType.TRANSFER,
                "one posting", List.of(new PostingRequest(own.id(), 10, CAD, Layer.POSTED))))));
        assertEquals(RejectionCode.ZERO_AMOUNT, rejected(ledger().post(new EntryRequest(EntryType.TRANSFER,
                "zero", List.of(new PostingRequest(own.id(), 10, CAD, Layer.POSTED),
                new PostingRequest(usd.id(), 0, CurrencyCode.USD, Layer.POSTED),
                new PostingRequest(own.id(), -10, CAD, Layer.POSTED))))));
        assertEquals(RejectionCode.CURRENCY_MISMATCH, rejected(ledger().post(new EntryRequest(EntryType.TRANSFER,
                "mismatch", List.of(new PostingRequest(own.id(), 10, CurrencyCode.USD, Layer.POSTED),
                new PostingRequest(usd.id(), -10, CurrencyCode.USD, Layer.POSTED))))));
        assertEquals(RejectionCode.UNKNOWN_ACCOUNT, rejected(ledger().post(new EntryRequest(EntryType.TRANSFER,
                "missing", List.of(new PostingRequest(missing, 10, CAD, Layer.POSTED),
                new PostingRequest(own.id(), -10, CAD, Layer.POSTED))))));

        assertTrue(ledger().entries(EntryQuery.firstPage(10), Cursor.NONE).items().isEmpty(),
                "a rejected posting stores nothing");
        assertEquals(0L, ledger().balances(own.id()).version());
    }

    @Test
    default void postRejectsAnOverdraftUnlessTheEntryTypeIsForced() {
        Account source = account("source", AccountType.ASSET);
        Account sink = account("sink", AccountType.ASSET);
        Account equity = account("opening_equity", AccountType.EQUITY);
        posted(ledger().post(opening(source.id(), equity.id(), 1000)));

        assertEquals(RejectionCode.INSUFFICIENT_FUNDS, rejected(ledger().post(transfer(source.id(), sink.id(), 1001))));
        assertEquals(1000L, ledger().balances(source.id()).posted(), "a rejected entry changes nothing");

        PostResult.Posted forced = assertInstanceOf(PostResult.Posted.class,
                ledger().post(new EntryRequest(EntryType.PROCESSOR_ADJUSTMENT, "adjustment", List.of(
                        new PostingRequest(source.id(), -2000, CAD, Layer.POSTED),
                        new PostingRequest(sink.id(), 2000, CAD, Layer.POSTED)))));
        assertTrue(forced.overdrawnByForcedEntry());
        assertTrue(forced.entry().forced());
        assertEquals(-1000L, ledger().balances(source.id()).posted());
    }

    @Test
    default void theFundsGuardAcceptsEntriesThatDoNotLowerAnAlreadyNegativeAccount() {
        Account asset = account("asset", AccountType.ASSET);
        Account sink = account("sink", AccountType.ASSET);
        // a forced entry is the only way to take the account below its floor (FR-1.6)
        PostResult.Posted forced = assertInstanceOf(PostResult.Posted.class,
                ledger().post(new EntryRequest(EntryType.PROCESSOR_ADJUSTMENT, "forced debit", List.of(
                        new PostingRequest(asset.id(), -1500, CAD, Layer.POSTED),
                        new PostingRequest(sink.id(), 1500, CAD, Layer.POSTED)))));
        assertTrue(forced.overdrawnByForcedEntry());
        assertEquals(-1500L, ledger().balances(asset.id()).available());
        long versionBefore = ledger().balances(asset.id()).version();

        // PENDING postings do not lower the available balance, so the overdrawn account may still have them
        posted(ledger().post(new EntryRequest(EntryType.PAYMENT_CAPTURE, "pending capture", List.of(
                new PostingRequest(sink.id(), 200, CAD, Layer.PENDING),
                new PostingRequest(asset.id(), -200, CAD, Layer.PENDING)))));
        assertEquals(-1500L, ledger().balances(asset.id()).available(), "PENDING funds never change availability");
        assertEquals(versionBefore + 1, ledger().balances(asset.id()).version());

        // an entry that raises the available balance is accepted too
        posted(ledger().post(new EntryRequest(EntryType.TRANSFER, "pay the receivable down", List.of(
                new PostingRequest(asset.id(), 500, CAD, Layer.POSTED),
                new PostingRequest(sink.id(), -500, CAD, Layer.POSTED)))));
        assertEquals(-1000L, ledger().balances(asset.id()).available());

        // but one that lowers it further is still rejected
        assertEquals(RejectionCode.INSUFFICIENT_FUNDS,
                rejected(ledger().post(transfer(asset.id(), sink.id(), 100))));
        assertEquals(-1000L, ledger().balances(asset.id()).available(), "a rejected entry changes nothing");
        assertEquals(versionBefore + 2, ledger().balances(asset.id()).version());
    }

    @Test
    default void reverseNegatesTheEntryAndLinksBothWays() {
        Account source = account("source", AccountType.ASSET);
        Account sink = account("sink", AccountType.ASSET);
        Account equity = account("opening_equity", AccountType.EQUITY);
        posted(ledger().post(opening(source.id(), equity.id(), 1000)));
        JournalEntry entry = posted(ledger().post(transfer(source.id(), sink.id(), 100)));
        clock().advance(Duration.ofMinutes(5));

        JournalEntry reversal = posted(ledger().reverse(entry.id(), "duplicate of the transfer"));

        assertEquals(EntryType.REVERSAL, reversal.type());
        assertEquals(Optional.of(entry.id()), reversal.reverses());
        assertEquals("duplicate of the transfer", reversal.reversalReason());
        assertEquals(entry.effectiveAt().plus(Duration.ofMinutes(5)), reversal.effectiveAt());
        assertEquals(entry.postings().size(), reversal.postings().size());
        for (int i = 0; i < entry.postings().size(); i++) {
            assertEquals(entry.postings().get(i).accountId(), reversal.postings().get(i).accountId());
            assertEquals(entry.postings().get(i).currency(), reversal.postings().get(i).currency());
            assertEquals(entry.postings().get(i).layer(), reversal.postings().get(i).layer());
            assertEquals(-entry.postings().get(i).amountMinor(), reversal.postings().get(i).amountMinor());
        }
        assertEquals(1000L, ledger().balances(source.id()).posted(), "the reversal restores the state before");
        assertEquals(0L, ledger().balances(sink.id()).posted());
        assertEquals(RejectionCode.ALREADY_REVERSED, rejected(ledger().reverse(entry.id(), "again")));
        assertThrows(IllegalArgumentException.class,
                () -> ledger().reverse(new EntryId("je_" + "0".repeat(26)), "unknown"));
        assertThrows(IllegalArgumentException.class, () -> ledger().reverse(entry.id(), "  "));
    }

    @Test
    default void postWithAReversesLinkRejectsASecondReversalToo() {
        Account source = account("source", AccountType.ASSET);
        Account sink = account("sink", AccountType.ASSET);
        Account equity = account("opening_equity", AccountType.EQUITY);
        posted(ledger().post(opening(source.id(), equity.id(), 1000)));
        JournalEntry entry = posted(ledger().post(transfer(source.id(), sink.id(), 100)));
        posted(ledger().reverse(entry.id(), "first"));

        EntryRequest second = new EntryRequest(EntryType.REVERSAL, "another reversal", List.of(
                new PostingRequest(sink.id(), -100, CAD, Layer.POSTED),
                new PostingRequest(source.id(), 100, CAD, Layer.POSTED)), Optional.of(entry.id()), Map.of());

        assertEquals(RejectionCode.ALREADY_REVERSED, rejected(ledger().post(second)));
    }

    @Test
    default void balancesPresentInNormalSideIncludingEncumbrances() {
        Account asset = account("asset", AccountType.ASSET);
        Account contra = account("holds_contra", AccountType.LIABILITY);
        posted(ledger().post(opening(asset.id(), contra.id(), 1000)));
        posted(ledger().post(new EntryRequest(EntryType.HOLD, "hold", List.of(
                new PostingRequest(asset.id(), 300, CAD, Layer.ENCUMBERED),
                new PostingRequest(contra.id(), -300, CAD, Layer.ENCUMBERED)))));

        Balances assetBalances = ledger().balances(asset.id());
        assertEquals(1000L, assetBalances.posted());
        assertEquals(1000L, assetBalances.pending());
        assertEquals(700L, assetBalances.available(), "available = posted - |encumbered|");
        assertEquals(2L, assetBalances.version());
        assertEquals(clock().instant(), assetBalances.asOf());

        Balances contraBalances = ledger().balances(contra.id());
        assertEquals(1000L, contraBalances.posted(), "a credit-normal account presents its storage sum negated");
        assertEquals(700L, contraBalances.available());
    }

    @Test
    default void trialBalanceSumsDebitsCreditsAndNetsZeroPerCurrencyAndLayer() {
        Account cadAsset = account("cad_asset", AccountType.ASSET);
        Account cadLiability = account("cad_liability", AccountType.LIABILITY);
        Account usdAsset = account("usd_asset", AccountType.ASSET, CurrencyCode.USD);
        Account usdLiability = account("usd_liability", AccountType.LIABILITY, CurrencyCode.USD);
        Account jpyAsset = account("jpy_asset", AccountType.ASSET, CurrencyCode.JPY);
        Account jpyLiability = account("jpy_liability", AccountType.LIABILITY, CurrencyCode.JPY);
        posted(ledger().post(new EntryRequest(EntryType.OPENING, "cad", List.of(
                new PostingRequest(cadAsset.id(), 1000, CAD, Layer.POSTED),
                new PostingRequest(cadLiability.id(), -1000, CAD, Layer.POSTED)))));
        posted(ledger().post(new EntryRequest(EntryType.PAYMENT_CAPTURE, "cad pending", List.of(
                new PostingRequest(cadAsset.id(), 250, CAD, Layer.PENDING),
                new PostingRequest(cadLiability.id(), -250, CAD, Layer.PENDING)))));
        posted(ledger().post(new EntryRequest(EntryType.OPENING, "usd", List.of(
                new PostingRequest(usdAsset.id(), 500, CurrencyCode.USD, Layer.POSTED),
                new PostingRequest(usdLiability.id(), -500, CurrencyCode.USD, Layer.POSTED)))));
        posted(ledger().post(new EntryRequest(EntryType.OPENING, "jpy", List.of(
                new PostingRequest(jpyAsset.id(), 100, CurrencyCode.JPY, Layer.POSTED),
                new PostingRequest(jpyLiability.id(), -100, CurrencyCode.JPY, Layer.POSTED)))));

        TrialBalance trialBalance = ledger().trialBalance(Optional.empty());

        assertTotals(trialBalance.totals(CAD, Layer.POSTED), 1000, 1000);
        assertTotals(trialBalance.totals(CAD, Layer.PENDING), 250, 250);
        assertTotals(trialBalance.totals(CurrencyCode.USD, Layer.POSTED), 500, 500);
        assertTotals(trialBalance.totals(CurrencyCode.JPY, Layer.POSTED), 100, 100);
        assertTotals(trialBalance.totals(CAD, Layer.ENCUMBERED), 0, 0);
        assertTrue(trialBalance.balanced());
    }

    @Test
    default void entriesAreNewestFirstAndPaginateStablyOnEqualEffectiveAt() {
        Account source = account("source", AccountType.ASSET);
        Account sink = account("sink", AccountType.ASSET);
        Account equity = account("opening_equity", AccountType.EQUITY);
        List<JournalEntry> written = new ArrayList<>();
        written.add(posted(ledger().post(opening(source.id(), equity.id(), 1000))));
        for (int i = 1; i <= 4; i++) {
            written.add(posted(ledger().post(transfer(source.id(), sink.id(), i))));
        }
        written.sort(Comparator.comparing(JournalEntry::effectiveAt)
                .thenComparing(entry -> entry.id().value())
                .reversed());

        EntryQuery query = EntryQuery.firstPage(2);
        List<JournalEntry> seen = new ArrayList<>();
        Cursor cursor = Cursor.NONE;
        while (true) {
            Page<JournalEntry> page = ledger().entries(query, cursor);
            seen.addAll(page.items());
            if (page.next().isEmpty()) {
                break;
            }
            cursor = page.next().get();
        }

        assertEquals(5, seen.size());
        assertEquals(written.stream().map(JournalEntry::id).toList(), seen.stream().map(JournalEntry::id).toList(),
                "newest first, stable on equal effective_at (ordered by id)");
        assertEquals(5, seen.stream().map(JournalEntry::id).distinct().count(), "no duplicates across pages");
        assertThrows(IllegalArgumentException.class,
                () -> ledger().entries(query, Cursor.of("je_" + "0".repeat(26))));
    }

    @Test
    default void entriesApplyEveryFilter() {
        Account a = account("a", AccountType.ASSET);
        Account b = account("b", AccountType.ASSET);
        Account equity = account("opening_equity", AccountType.EQUITY);
        JournalEntry opening = posted(ledger().post(opening(a.id(), equity.id(), 1000)));
        clock().advance(Duration.ofMinutes(1));
        JournalEntry first = posted(ledger().post(transfer(a.id(), b.id(), 100)));
        clock().advance(Duration.ofMinutes(1));
        JournalEntry second = posted(ledger().post(transfer(b.id(), a.id(), 50)));

        assertEquals(List.of(second.id(), first.id(), opening.id()), ids(ledger().entries(new EntryQuery(
                Optional.of(a.id()), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), 10), Cursor.NONE)));
        assertEquals(List.of(second.id(), first.id()), ids(ledger().entries(new EntryQuery(Optional.of(b.id()),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), 10),
                Cursor.NONE)));
        assertEquals(List.of(opening.id()), ids(ledger().entries(new EntryQuery(Optional.empty(),
                Optional.of(EntryType.OPENING), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), 10), Cursor.NONE)));
        assertEquals(List.of(second.id(), first.id(), opening.id()), ids(ledger().entries(new EntryQuery(
                Optional.empty(), Optional.empty(), Optional.of(CAD), Optional.empty(), Optional.empty(),
                Optional.empty(), 10), Cursor.NONE)));
        assertEquals(List.of(second.id()), ids(ledger().entries(new EntryQuery(Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.of(second.effectiveAt()), Optional.empty(), Optional.empty(), 10),
                Cursor.NONE)), "the from boundary is inclusive");
        assertEquals(List.of(opening.id()), ids(ledger().entries(new EntryQuery(Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.of(opening.effectiveAt()), Optional.empty(), 10),
                Cursor.NONE)), "the to boundary is inclusive");
        String search = first.id().value().substring(first.id().value().length() - 6);
        assertEquals(List.of(first.id()), ids(ledger().entries(new EntryQuery(Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(search), 10), Cursor.NONE)));
    }

    @Test
    default void verifyIntegrityIsOkAfterWritesAndCountsWhatWasWritten() {
        Account source = account("source", AccountType.ASSET);
        Account sink = account("sink", AccountType.ASSET);
        Account equity = account("opening_equity", AccountType.EQUITY);
        posted(ledger().post(opening(source.id(), equity.id(), 1000)));
        posted(ledger().post(transfer(source.id(), sink.id(), 100)));

        IntegrityReport report = ledger().verifyIntegrity();

        assertTrue(report.ok(), "projections equal the recomputed sums: " + report.projectionMismatches());
        assertEquals(3, report.accountsChecked());
        assertEquals(2, report.entriesChecked());
        assertTrue(report.projectionMismatches().isEmpty());
        assertTrue(report.unbalancedEntries().isEmpty());
    }

    private static void assertTotals(Totals totals, long debits, long credits) {
        assertEquals(debits, totals.debits());
        assertEquals(credits, totals.credits());
        assertEquals(debits - credits, totals.net());
    }

    private static List<EntryId> ids(Page<JournalEntry> page) {
        return page.items().stream().map(JournalEntry::id).toList();
    }
}
