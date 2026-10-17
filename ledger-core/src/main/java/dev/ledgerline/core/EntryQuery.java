package dev.ledgerline.core;

import java.time.Instant;
import java.util.Optional;

/**
 * Filters for {@link LedgerService#entries(EntryQuery, Cursor)}. Every filter is optional and
 * absent filters mean "no restriction".
 */
public record EntryQuery(Optional<AccountId> account, Optional<EntryType> type, Optional<CurrencyCode> currency,
                         Optional<Instant> fromEffectiveAt, Optional<Instant> toEffectiveAt,
                         Optional<String> search, int limit) {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 1000;

    public EntryQuery {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT + ": " + limit);
        }
    }

    /** No filters, newest first, one page. */
    public static EntryQuery firstPage(int limit) {
        return new EntryQuery(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), limit);
    }
}
