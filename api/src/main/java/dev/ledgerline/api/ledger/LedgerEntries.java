package dev.ledgerline.api.ledger;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.JournalEntry;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * The entry read side of the API: one entry by id and the reversal links, which the frozen
 * {@code LedgerService} port expresses only through pages. All reads go through
 * {@link LedgerWriter}, the journal's single access point.
 */
@Component
public class LedgerEntries {

    private final LedgerWriter writer;

    public LedgerEntries(LedgerWriter writer) {
        this.writer = Objects.requireNonNull(writer, "writer");
    }

    /** One entry and its postings, scoped to the merchant. */
    public Optional<JournalEntry> find(MerchantId merchant, EntryId id) {
        return writer.findEntry(id, merchant);
    }

    /** An entry together with the merchant whose journal holds it. */
    public record MerchantEntry(MerchantId merchant, JournalEntry entry) {
    }

    /**
     * Entries of every merchant that have no place on the broker yet, in id order: the feed of the
     * ledger topic. This is the one read here that isn't scoped to a merchant, so nothing that
     * answers a request may use it.
     *
     * @param after only entries with a higher id, or empty to look from the start of the journal
     */
    public List<MerchantEntry> withoutBrokerOffset(Optional<EntryId> after, int limit) {
        return writer.entriesWithoutBrokerOffset(after, limit);
    }

    /** For each entry, the id of the reversal entry that reverses it, when there is one. */
    public Map<EntryId, EntryId> reversedBy(MerchantId merchant, List<EntryId> entryIds) {
        return writer.reversedBy(entryIds, merchant);
    }

    /** The id of the reversal entry that reverses this one, when there is one. */
    public Optional<EntryId> reversedBy(MerchantId merchant, EntryId id) {
        return Optional.ofNullable(reversedBy(merchant, List.of(id)).get(id));
    }
}
