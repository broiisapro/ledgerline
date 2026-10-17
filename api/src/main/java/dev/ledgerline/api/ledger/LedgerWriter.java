package dev.ledgerline.api.ledger;

import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.POSTINGS;

import dev.ledgerline.core.JournalEntry;
import java.util.List;
import org.jooq.DSLContext;
import org.jooq.Table;
import org.springframework.stereotype.Component;

/**
 * The only class allowed to reference the {@code JOURNAL_ENTRIES} and {@code POSTINGS} jOOQ tables
 * (decision A5), and the only one that ever writes them, with {@code insertInto}. An ArchUnit rule
 * enforces both directions: no other class may touch the tables, and this class must still touch
 * them, so the rule cannot pass because the writer stopped using them.
 */
@Component
public class LedgerWriter {

    /**
     * The append-only tables this writer owns. The ledger engine appends through
     * {@link #append(JournalEntry)}; corrections are new reversing entries (FR-1.3).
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
     * Appends one entry and its postings inside the caller's transaction. Implemented by the ledger
     * engine in Epic 01; the frozen port it serves is {@link dev.ledgerline.core.LedgerService}.
     */
    public void append(JournalEntry entry) {
        throw new UnsupportedOperationException(
                "the jOOQ ledger writer lands with the ledger engine (Epic 01)");
    }
}
