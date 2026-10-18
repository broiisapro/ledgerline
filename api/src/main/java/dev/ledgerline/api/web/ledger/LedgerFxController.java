package dev.ledgerline.api.web.ledger;

import dev.ledgerline.api.auth.CurrentMerchant;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.FxQuote;
import dev.ledgerline.api.ledger.FxQuoteId;
import dev.ledgerline.api.ledger.LedgerEntries;
import dev.ledgerline.api.ledger.LedgerFx;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * FX over HTTP (FR-1.9): quote a rate for 60 seconds, list quotes, and convert a quote into one
 * balanced four-posting entry.
 */
@RestController
public class LedgerFxController {

    private final LedgerFx fx;
    private final LedgerEntries entries;
    private final CurrentMerchant currentMerchant;

    public LedgerFxController(LedgerFx fx, LedgerEntries entries, CurrentMerchant currentMerchant) {
        this.fx = fx;
        this.entries = entries;
        this.currentMerchant = currentMerchant;
    }

    /** {@code POST /v1/fx/quotes}; 201 with the quote. */
    @PostMapping("/v1/fx/quotes")
    @ResponseStatus(HttpStatus.CREATED)
    public FxQuoteResponse createQuote(@Valid @RequestBody CreateFxQuoteRequest request) {
        MerchantId merchant = currentMerchant.require();
        FxQuote quote = fx.createQuote(merchant, request.fromCurrency(), request.toCurrency(),
                request.fromAmountMinor());
        return FxQuoteResponse.from(quote);
    }

    /** {@code GET /v1/fx/quotes}; newest first, cursor-paged. */
    @GetMapping("/v1/fx/quotes")
    public FxQuoteListResponse listQuotes(@RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        Page<FxQuote> page = fx.listQuotes(currentMerchant.require(),
                cursor == null ? Cursor.NONE : Cursor.of(cursor), limit);
        return new FxQuoteListResponse(page.items().stream().map(FxQuoteResponse::from).toList(),
                page.next().map(Cursor::value).orElse(null));
    }

    /** {@code POST /v1/fx/conversions}; 201 with the FX_CONVERSION entry. */
    @PostMapping("/v1/fx/conversions")
    @ResponseStatus(HttpStatus.CREATED)
    public JournalEntryResponse convert(@Valid @RequestBody CreateFxConversionRequest request) {
        MerchantId merchant = currentMerchant.require();
        JournalEntry entry = fx.convert(merchant, new FxQuoteId(request.quoteId()));
        return JournalEntryResponse.from(entry, merchant, entries.reversedBy(merchant, entry.id()));
    }

    /** The contract's {@code CreateFxQuoteRequest}. */
    public record CreateFxQuoteRequest(@NotNull CurrencyCode fromCurrency, @NotNull CurrencyCode toCurrency,
            @NotNull @Min(1) Long fromAmountMinor) {
    }

    /** The contract's {@code CreateFxConversionRequest}. */
    public record CreateFxConversionRequest(@NotNull String quoteId) {
    }

    /** The contract's {@code FxQuoteList}; {@code next_cursor} is null on the last page. */
    public record FxQuoteListResponse(List<FxQuoteResponse> data, String nextCursor) {
    }
}
