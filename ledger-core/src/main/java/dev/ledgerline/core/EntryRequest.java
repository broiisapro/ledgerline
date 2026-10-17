package dev.ledgerline.core;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A request to post one journal entry (FR-1.2): 2 to 100 postings that sum to zero per currency
 * per layer. {@code reverses} carries the entry being reversed when this request is a reversal.
 */
public record EntryRequest(EntryType type, String description, List<PostingRequest> postings,
                           Optional<EntryId> reverses, Map<String, String> metadata) {

    public EntryRequest {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(description, "description");
        postings = List.copyOf(Objects.requireNonNull(postings, "postings"));
        reverses = Objects.requireNonNull(reverses, "reverses");
        metadata = Map.copyOf(Objects.requireNonNull(metadata, "metadata"));
    }

    /** Convenience constructor for the common case: no reversal, no metadata. */
    public EntryRequest(EntryType type, String description, List<PostingRequest> postings) {
        this(type, description, postings, Optional.empty(), Map.of());
    }
}
