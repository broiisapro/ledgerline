package dev.ledgerline.core;

import java.time.Instant;
import java.util.Objects;

/**
 * One stored leg of a journal entry. Amounts stay signed (debit positive) in storage; the entry id
 * and the account are the natural key of a posting within its entry.
 */
public record Posting(EntryId entryId, AccountId accountId, long amountMinor, CurrencyCode currency,
                      Layer layer, Instant effectiveAt) {

    public Posting {
        Objects.requireNonNull(entryId, "entryId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(layer, "layer");
        Objects.requireNonNull(effectiveAt, "effectiveAt");
        if (amountMinor == 0) {
            throw new IllegalArgumentException("a posting amount can never be zero");
        }
    }

    /** This posting with the opposite sign, for building the reversal of an entry. */
    public Posting negate(EntryId reversalEntryId, Instant reversalEffectiveAt) {
        return new Posting(reversalEntryId, accountId, Math.negateExact(amountMinor), currency, layer,
                reversalEffectiveAt);
    }
}
