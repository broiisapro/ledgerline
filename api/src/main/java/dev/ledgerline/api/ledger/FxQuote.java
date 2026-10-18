package dev.ledgerline.api.ledger;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * An FX quote (FR-1.9): a rate locked for 60 seconds, the target amount it implies, and the entry
 * that consumed it, when one did.
 */
public record FxQuote(FxQuoteId id, CurrencyCode fromCurrency, CurrencyCode toCurrency, long fromAmountMinor,
                      long toAmountMinor, BigDecimal rate, String source, Instant expiresAt,
                      Optional<Instant> usedAt, Optional<EntryId> conversionEntryId, Instant createdAt) {

    public FxQuote {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(fromCurrency, "fromCurrency");
        Objects.requireNonNull(toCurrency, "toCurrency");
        Objects.requireNonNull(rate, "rate");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(expiresAt, "expiresAt");
        usedAt = Objects.requireNonNull(usedAt, "usedAt");
        conversionEntryId = Objects.requireNonNull(conversionEntryId, "conversionEntryId");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
