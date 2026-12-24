package dev.ledgerline.api.web.ledger;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Posting;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The contract's {@code JournalEntry} and {@code Posting}. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record JournalEntryResponse(String id, String merchantId, String type, String description,
                                   OffsetDateTime effectiveAt, OffsetDateTime createdAt, String reversesEntryId,
                                   String reversedByEntryId, List<PostingResponse> postings,
                                   FxConversion fx, Map<String, String> metadata) {

    public static JournalEntryResponse from(JournalEntry entry, MerchantId merchant, Optional<EntryId> reversedBy) {
        return new JournalEntryResponse(entry.id().value(), merchant.value(), entry.type().name(), entry.description(),
                OffsetDateTime.ofInstant(entry.effectiveAt(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(entry.createdAt(), ZoneOffset.UTC),
                entry.reverses().map(EntryId::value).orElse(null),
                reversedBy.map(EntryId::value).orElse(null),
                entry.postings().stream().map(PostingResponse::from).toList(),
                FxConversion.from(entry),
                entry.metadata());
    }

    /**
     * The contract's {@code FxConversionInfo}, present only on FX_CONVERSION entries; it is rendered
     * from the entry's metadata, which the FX engine writes.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FxConversion(String quoteId, String fromCurrency, String toCurrency, String rate) {

        static FxConversion from(JournalEntry entry) {
            if (entry.type() != dev.ledgerline.core.EntryType.FX_CONVERSION) {
                return null;
            }
            Map<String, String> metadata = entry.metadata();
            return new FxConversion(metadata.get("quote_id"), metadata.get("from_currency"),
                    metadata.get("to_currency"), metadata.get("rate"));
        }
    }

    /** The contract's {@code Posting}: no id, because a posting is identified by its entry and account. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PostingResponse(String accountId, String currency, String layer, long amountMinor) {

        static PostingResponse from(Posting posting) {
            return new PostingResponse(posting.accountId().value(), posting.currency().name(),
                    posting.layer().name(), posting.amountMinor());
        }
    }
}
