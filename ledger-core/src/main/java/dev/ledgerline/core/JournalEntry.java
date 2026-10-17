package dev.ledgerline.core;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A stored journal entry and its postings. Journal entries are append-only: corrections happen by
 * posting a reversal (FR-1.3), never by updating or deleting one.
 *
 * <p>{@code effectiveAt} is server-assigned as {@code max(now, last_effective_at of every touched
 * account)} so that each account's history is monotone (FR-1.7); {@code createdAt} is the instant
 * the entry was written, which is what the API and the row expose as creation time. A reversal is
 * found from its target through the {@code reverses} link of the reversal entry.
 */
public record JournalEntry(EntryId id, EntryType type, String description, Instant effectiveAt,
                           Instant createdAt, Optional<EntryId> reverses, String reversalReason,
                           boolean forced, Map<String, String> metadata, List<Posting> postings) {

    public JournalEntry {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(effectiveAt, "effectiveAt");
        Objects.requireNonNull(createdAt, "createdAt");
        reverses = Objects.requireNonNull(reverses, "reverses");
        reversalReason = reversalReason == null ? "" : reversalReason;
        metadata = Map.copyOf(Objects.requireNonNull(metadata, "metadata"));
        postings = List.copyOf(Objects.requireNonNull(postings, "postings"));
    }

    /** The postings of this entry in one currency and layer. */
    public List<Posting> postingsIn(CurrencyCode currency, Layer layer) {
        return postings.stream()
                .filter(p -> p.currency() == currency && p.layer() == layer)
                .toList();
    }

    /** Sum of this entry's postings in one currency and layer; zero for a balanced entry. */
    public long sumIn(CurrencyCode currency, Layer layer) {
        long sum = 0;
        for (Posting posting : postings) {
            if (posting.currency() == currency && posting.layer() == layer) {
                sum = Math.addExact(sum, posting.amountMinor());
            }
        }
        return sum;
    }

    /** True when every currency/layer group of this entry sums to zero (FR-1.2). */
    public boolean balanced() {
        return postings.stream()
                .map(posting -> Map.entry(posting.currency(), posting.layer()))
                .distinct()
                .allMatch(group -> sumIn(group.getKey(), group.getValue()) == 0);
    }
}
