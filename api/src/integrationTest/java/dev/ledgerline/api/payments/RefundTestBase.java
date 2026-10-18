package dev.ledgerline.api.payments;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.Posting;
import dev.ledgerline.core.PostingRequest;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Shared fixtures for the refund suites: a confirmed intent and POSTED available funds. The seed
 * posts an unguarded opening transfer from {@code platform_equity} to {@code merchant_balance},
 * because a merchant's available balance starts at zero (capture funds are PENDING until
 * settlement) and a refund requires available funds (FR-1.15).
 */
abstract class RefundTestBase extends PostgresIT {

    @Autowired
    protected PaymentIntents intents;

    @Autowired
    protected PaymentConfirmations confirmations;

    @Autowired
    protected Refunds refunds;

    @Autowired
    protected MerchantLedgers ledgers;

    @Autowired
    protected LedgerAccounts accounts;

    @Autowired
    protected LedgerEntries entries;

    /** Creates an intent and confirms it with the always-approving test token. */
    protected String confirmedIntent(AuthTestSupport.NewMerchant merchant, long amountMinor,
            CurrencyCode currency) {
        String intentId = intents.create(merchant.merchantId(), amountMinor, currency, "refund test", Map.of()).id();
        PaymentConfirmations.ChargeAttempt attempt = confirmations.begin(merchant.merchantId(), intentId,
                new PaymentConfirmations.ConfirmCommand("pm_test_visa", null, null, null));
        PaymentConfirmations.ChargeCall call = confirmations.charge(attempt);
        ledgers.inRetryingTransaction(() -> confirmations.finish(attempt, call));
        return intentId;
    }

    /** Posts POSTED funds so the merchant's available balance covers refunds (FR-1.15). */
    protected void seedAvailableFunds(AuthTestSupport.NewMerchant merchant, CurrencyCode currency, long amount) {
        Account balance = requireAccount(merchant, "merchant_balance", currency);
        Account equity = requireAccount(merchant, "platform_equity", currency);
        PostResult result = ledgers.engineForMerchant(merchant.merchantId()).postWithoutFundsGuard(
                new EntryRequest(EntryType.OPENING, "refund test seed",
                        List.of(new PostingRequest(equity.id(), amount, currency, Layer.POSTED),
                                new PostingRequest(balance.id(), -amount, currency, Layer.POSTED))));
        if (result instanceof PostResult.Rejected rejected) {
            throw new AssertionError("the seed entry was rejected: " + rejected.detail());
        }
    }

    protected Account requireAccount(AuthTestSupport.NewMerchant merchant, String code, CurrencyCode currency) {
        return accounts.findByCode(merchant.merchantId(), code, currency)
                .orElseThrow(() -> new AssertionError("no account " + code + " in " + currency));
    }

    protected JournalEntry requireEntry(AuthTestSupport.NewMerchant merchant, String entryId) {
        return entries.find(merchant.merchantId(), new dev.ledgerline.core.EntryId(entryId))
                .orElseThrow(() -> new AssertionError("no entry " + entryId));
    }

    /** The sum of an entry's postings on one account. */
    protected static long postingSum(JournalEntry entry, Account account) {
        return entry.postings().stream()
                .filter(posting -> posting.accountId().equals(account.id()))
                .mapToLong(Posting::amountMinor)
                .sum();
    }

    protected static Optional<Posting> postingOn(JournalEntry entry, Account account) {
        return entry.postings().stream()
                .filter(posting -> posting.accountId().equals(account.id()))
                .findFirst();
    }
}
