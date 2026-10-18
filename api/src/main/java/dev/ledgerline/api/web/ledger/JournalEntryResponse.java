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
                                   Map<String, String> metadata) {

    static JournalEntryResponse from(JournalEntry entry, MerchantId merchant, Optional<EntryId> reversedBy) {
        return new JournalEntryResponse(entry.id().value(), merchant.value(), entry.type().name(), entry.description(),
                OffsetDateTime.ofInstant(entry.effectiveAt(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(entry.createdAt(), ZoneOffset.UTC),
                entry.reverses().map(EntryId::value).orElse(null),
                reversedBy.map(EntryId::value).orElse(null),
                entry.postings().stream().map(PostingResponse::from).toList(),
                entry.metadata());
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
