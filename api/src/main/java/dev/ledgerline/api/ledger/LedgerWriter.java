package dev.ledgerline.api.ledger;

import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.POSTINGS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Posting;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Table;
import org.springframework.stereotype.Component;

/**
 * The journal access point: the only class that references the {@code JOURNAL_ENTRIES} and
 * {@code POSTINGS} jOOQ tables (decision A5), and the only one that ever writes them — with
 * {@code insertInto}, never an update or a delete, because the journal is append-only (FR-1.3).
 * An ArchUnit rule enforces both directions: no other class may touch the tables, and this class
 * must still touch them, so the rule cannot pass because the writer stopped using them.
 *
 * <p>Reads of the append-only tables also live here, which is what the ArchUnit rule requires: it
 * admits exactly one application class as the owner of those tables, and the ledger engine's
 * point-in-time queries are reads of exactly the rows the writer appended.
 */
@Component
public class LedgerWriter {

    /**
     * The append-only tables this writer owns. The ledger engine appends through
     * {@link #append(JournalEntry, MerchantId)}; corrections are new reversing entries (FR-1.3).
     */
    static final List<Table<?>> JOURNAL_TABLES = List.of(JOURNAL_ENTRIES, POSTINGS);

    private final DSLContext dsl;

    public LedgerWriter(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** The dialect-aware query context entries and postings are inserted through. */
    protected DSLContext dsl() {
        return dsl;
    }

    /**
     * Appends one entry and its postings inside the caller's transaction. The insert declares
     * {@code ON CONFLICT (reverses_entry_id) DO NOTHING}, which is the backstop for the one race
     * the application check cannot close: two transactions reversing the same entry at once. It
     * inserts nothing and returns {@code false} for the loser, instead of aborting the transaction
     * with a unique violation.
     *
     * @return true when the entry and its postings were written; false when a reversal lost the race
     *     and the target was already reversed by a concurrent transaction
     */
    public boolean append(JournalEntry entry, MerchantId merchant) {
        Objects.requireNonNull(entry, "entry");
        int inserted = dsl.insertInto(JOURNAL_ENTRIES)
                .set(JOURNAL_ENTRIES.ID, entry.id().value())
                .set(JOURNAL_ENTRIES.MERCHANT_ID, merchant == null ? null : merchant.value())
                .set(JOURNAL_ENTRIES.TYPE, entry.type().name())
                .set(JOURNAL_ENTRIES.DESCRIPTION, entry.description())
                .set(JOURNAL_ENTRIES.EFFECTIVE_AT, offsetDateTime(entry.effectiveAt()))
                .set(JOURNAL_ENTRIES.REVERSES_ENTRY_ID, entry.reverses().map(EntryId::value).orElse(null))
                .set(JOURNAL_ENTRIES.REVERSAL_REASON, entry.reversalReason())
                .set(JOURNAL_ENTRIES.FORCED, entry.forced())
                .set(JOURNAL_ENTRIES.METADATA, LedgerJson.toJsonb(entry.metadata()))
                .set(JOURNAL_ENTRIES.CREATED_AT, offsetDateTime(entry.createdAt()))
                .onConflict(JOURNAL_ENTRIES.REVERSES_ENTRY_ID)
                .doNothing()
                .execute();
        if (inserted == 0) {
            return false;
        }
        for (int index = 0; index < entry.postings().size(); index++) {
            Posting posting = entry.postings().get(index);
            dsl.insertInto(POSTINGS)
                    .set(POSTINGS.ID, postingId(entry.id(), index))
                    .set(POSTINGS.ENTRY_ID, entry.id().value())
                    .set(POSTINGS.ACCOUNT_ID, posting.accountId().value())
                    .set(POSTINGS.CURRENCY, posting.currency().name())
                    .set(POSTINGS.LAYER, posting.layer().name())
                    .set(POSTINGS.AMOUNT_MINOR, posting.amountMinor())
                    .set(POSTINGS.EFFECTIVE_AT, offsetDateTime(posting.effectiveAt()))
                    .set(POSTINGS.CREATED_AT, offsetDateTime(entry.createdAt()))
                    .execute();
        }
        return true;
    }

    /** True when the entry exists in the merchant's journal (any merchant when {@code merchant} is null). */
    public boolean entryExists(EntryId id, MerchantId merchant) {
        var query = dsl.selectOne()
                .from(JOURNAL_ENTRIES)
                .where(JOURNAL_ENTRIES.ID.eq(id.value()));
        if (merchant != null) {
            query = query.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        return query.fetchOptional().isPresent();
    }

    /** True when some entry already reverses {@code id} (any merchant when {@code merchant} is null). */
    public boolean reversalExists(EntryId id, MerchantId merchant) {
        var query = dsl.selectOne()
                .from(JOURNAL_ENTRIES)
                .where(JOURNAL_ENTRIES.REVERSES_ENTRY_ID.eq(id.value()));
        if (merchant != null) {
            query = query.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        return query.fetchOptional().isPresent();
    }

    static String postingId(EntryId entry, int index) {
        return entry.value() + ":" + String.format(Locale.ROOT, "%03d", index);
    }

    static OffsetDateTime offsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static Optional<Instant> instant(OffsetDateTime value) {
        return Optional.ofNullable(value).map(OffsetDateTime::toInstant);
    }
}
