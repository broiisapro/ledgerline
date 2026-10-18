package dev.ledgerline.api.web.ledger;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.ledger.FxQuote;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** The contract's {@code FxQuote}: the rate is the 8-decimal string the contract pattern requires. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FxQuoteResponse(String id, String fromCurrency, String toCurrency, long fromAmountMinor,
                              long toAmountMinor, String rate, OffsetDateTime expiresAt, OffsetDateTime createdAt) {

    static FxQuoteResponse from(FxQuote quote) {
        return new FxQuoteResponse(quote.id().value(), quote.fromCurrency().name(), quote.toCurrency().name(),
                quote.fromAmountMinor(), quote.toAmountMinor(), quote.rate().toPlainString(),
                OffsetDateTime.ofInstant(quote.expiresAt(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(quote.createdAt(), ZoneOffset.UTC));
    }
}
