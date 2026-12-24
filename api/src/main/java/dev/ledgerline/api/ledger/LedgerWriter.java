package dev.ledgerline.api.ledger;

import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.LEDGER_BROKER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.POSTINGS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.ledger.LedgerEntries.MerchantEntry;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryQuery;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Posting;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Table;
import org.jooq.impl.DSL;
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
     * Appends one entry and its postings inside the caller's transaction. A reversal entry declares
     * {@code ON CONFLICT (reverses_entry_id) DO NOTHING}, which is the backstop for the one race the
     * application check cannot close: two transactions reversing the same entry at once. It inserts
     * nothing and returns {@code false} for the loser, instead of aborting the transaction with a
     * unique violation. Ordinary entries insert plainly: {@code ON CONFLICT} on a column that is
     * NULL for every row makes each insert scan the whole NULL run of the arbiter index, which is
     * pure overhead on the hot path.
     *
     * @return true when the entry and its postings were written; false when a reversal lost the race
     *     and the target was already reversed by a concurrent transaction
     */
    public boolean append(JournalEntry entry, MerchantId merchant) {
        Objects.requireNonNull(entry, "entry");
        var insert = dsl.insertInto(JOURNAL_ENTRIES)
                .set(JOURNAL_ENTRIES.ID, entry.id().value())
                .set(JOURNAL_ENTRIES.MERCHANT_ID, merchant == null ? null : merchant.value())
                .set(JOURNAL_ENTRIES.TYPE, entry.type().name())
                .set(JOURNAL_ENTRIES.DESCRIPTION, entry.description())
                .set(JOURNAL_ENTRIES.EFFECTIVE_AT, offsetDateTime(entry.effectiveAt()))
                .set(JOURNAL_ENTRIES.REVERSES_ENTRY_ID, entry.reverses().map(EntryId::value).orElse(null))
                .set(JOURNAL_ENTRIES.REVERSAL_REASON, entry.reversalReason())
                .set(JOURNAL_ENTRIES.FORCED, entry.forced())
                .set(JOURNAL_ENTRIES.METADATA, LedgerJson.toJsonb(entry.metadata()))
                .set(JOURNAL_ENTRIES.CREATED_AT, offsetDateTime(entry.createdAt()));
        int inserted = entry.reverses().isPresent()
                ? insert.onConflict(JOURNAL_ENTRIES.REVERSES_ENTRY_ID).doNothing().execute()
                : insert.execute();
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

    /** The entry and its postings, or empty when the merchant's journal does not hold it. */
    public Optional<JournalEntry> findEntry(EntryId id, MerchantId merchant) {
        var query = dsl.selectFrom(JOURNAL_ENTRIES).where(JOURNAL_ENTRIES.ID.eq(id.value()));
        if (merchant != null) {
            query = query.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        Record row = query.fetchOne();
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(toEntry(row, postingsFor(List.of(id.value())).getOrDefault(id.value(), List.of())));
    }

    /**
     * For each given entry, the id of the reversal entry that reverses it, when there is one. The
     * API presents it as {@code reversed_by_entry_id} on a journal entry.
     */
    public Map<EntryId, EntryId> reversedBy(List<EntryId> entryIds, MerchantId merchant) {
        if (entryIds.isEmpty()) {
            return Map.of();
        }
        var query = dsl.select(JOURNAL_ENTRIES.REVERSES_ENTRY_ID, JOURNAL_ENTRIES.ID)
                .from(JOURNAL_ENTRIES)
                .where(JOURNAL_ENTRIES.REVERSES_ENTRY_ID.in(entryIds.stream().map(EntryId::value).toList()));
        if (merchant != null) {
            query = query.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        Map<EntryId, EntryId> reversedBy = new LinkedHashMap<>();
        for (Record row : query.fetch()) {
            reversedBy.put(new EntryId(row.get(JOURNAL_ENTRIES.REVERSES_ENTRY_ID)),
                    new EntryId(row.get(JOURNAL_ENTRIES.ID)));
        }
        return reversedBy;
    }

    /**
     * One page of entries, newest first, with at most {@code query.limit() + 1} rows so the caller
     * can tell whether a next page exists. The ordering key is {@code (effective_at, id)}, and the
     * cursor is the id of the last entry of the previous page: pagination stays stable even when
     * many entries share the same effective instant.
     */
    public List<JournalEntry> entriesPage(EntryQuery query, Cursor cursor, MerchantId merchant) {
        Condition condition = DSL.noCondition();
        if (merchant != null) {
            condition = condition.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        if (query.type().isPresent()) {
            condition = condition.and(JOURNAL_ENTRIES.TYPE.eq(query.type().get().name()));
        }
        if (query.fromEffectiveAt().isPresent()) {
            condition = condition.and(JOURNAL_ENTRIES.EFFECTIVE_AT.ge(offsetDateTime(query.fromEffectiveAt().get())));
        }
        if (query.toEffectiveAt().isPresent()) {
            condition = condition.and(JOURNAL_ENTRIES.EFFECTIVE_AT.le(offsetDateTime(query.toEffectiveAt().get())));
        }
        if (query.account().isPresent()) {
            condition = condition.and(JOURNAL_ENTRIES.ID.in(dsl.select(POSTINGS.ENTRY_ID)
                    .from(POSTINGS)
                    .where(POSTINGS.ACCOUNT_ID.eq(query.account().get().value()))));
        }
        if (query.currency().isPresent()) {
            condition = condition.and(JOURNAL_ENTRIES.ID.in(dsl.select(POSTINGS.ENTRY_ID)
                    .from(POSTINGS)
                    .where(POSTINGS.CURRENCY.eq(query.currency().get().name()))));
        }
        if (query.search().isPresent()) {
            condition = condition.and(JOURNAL_ENTRIES.ID.contains(query.search().get()));
        }
        if (!cursor.isNone()) {
            Record cursorRow = cursorRow(cursor, merchant);
            condition = condition.and(DSL.row(JOURNAL_ENTRIES.EFFECTIVE_AT, JOURNAL_ENTRIES.ID)
                    .lt(cursorRow.get(JOURNAL_ENTRIES.EFFECTIVE_AT), cursorRow.get(JOURNAL_ENTRIES.ID)));
        }

        List<Record> rows = dsl.selectFrom(JOURNAL_ENTRIES)
                .where(condition)
                .orderBy(JOURNAL_ENTRIES.EFFECTIVE_AT.desc(), JOURNAL_ENTRIES.ID.desc())
                .limit(query.limit() + 1)
                .fetch();
        Map<String, List<Posting>> postings = postingsFor(rows.stream()
                .map(row -> row.get(JOURNAL_ENTRIES.ID))
                .toList());
        List<JournalEntry> entries = new ArrayList<>(rows.size());
        for (Record row : rows) {
            String id = row.get(JOURNAL_ENTRIES.ID);
            entries.add(toEntry(row, postings.getOrDefault(id, List.of())));
        }
        return entries;
    }

    /**
     * Entries of every merchant without a row in {@code ledger_broker_offsets}, in id order and
     * without locking them. An entry that belongs to no merchant is left out: the API never writes
     * one, and the contract's {@code JournalEntry} can't express it.
     */
    List<MerchantEntry> entriesWithoutBrokerOffset(Optional<EntryId> after, int limit) {
        List<Record> rows = dsl.select(JOURNAL_ENTRIES.fields())
                .from(JOURNAL_ENTRIES)
                .where(after.map(id -> JOURNAL_ENTRIES.ID.gt(id.value())).orElse(DSL.noCondition()))
                .and(JOURNAL_ENTRIES.MERCHANT_ID.isNotNull())
                .and(DSL.notExists(DSL.selectOne().from(LEDGER_BROKER_OFFSETS)
                        .where(LEDGER_BROKER_OFFSETS.ENTRY_ID.eq(JOURNAL_ENTRIES.ID))))
                .orderBy(JOURNAL_ENTRIES.ID)
                .limit(limit)
                .fetch(row -> (Record) row);
        Map<String, List<Posting>> postings = postingsFor(rows.stream()
                .map(row -> row.get(JOURNAL_ENTRIES.ID))
                .toList());
        return rows.stream()
                .map(row -> new MerchantEntry(new MerchantId(row.get(JOURNAL_ENTRIES.MERCHANT_ID)),
                        toEntry(row, postings.getOrDefault(row.get(JOURNAL_ENTRIES.ID), List.of()))))
                .toList();
    }

    private Record cursorRow(Cursor cursor, MerchantId merchant) {
        var query = dsl.select(JOURNAL_ENTRIES.EFFECTIVE_AT, JOURNAL_ENTRIES.ID)
                .from(JOURNAL_ENTRIES)
                .where(JOURNAL_ENTRIES.ID.eq(cursor.value()));
        if (merchant != null) {
            query = query.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        Record row = query.fetchOne();
        if (row == null) {
            throw new IllegalArgumentException("unknown cursor: " + cursor.value());
        }
        return row;
    }

    /**
     * Signed sums of one account's postings with {@code effective_at <= asOf}, per layer:
     * {@code [posted, pending, encumbered]} (FR-1.7's inclusive boundary). The query is served by
     * the {@code postings (account_id, effective_at)} index; the caller has already checked that the
     * account belongs to the merchant, so no join back to the entries is needed.
     */
    public long[] sumsAsOf(AccountId account, Instant asOf) {
        var query = dsl.select(POSTINGS.LAYER, DSL.sum(POSTINGS.AMOUNT_MINOR))
                .from(POSTINGS)
                .where(POSTINGS.ACCOUNT_ID.eq(account.value()))
                .and(POSTINGS.EFFECTIVE_AT.le(offsetDateTime(asOf)))
                .groupBy(POSTINGS.LAYER);
        long[] sums = new long[Layer.values().length];
        for (Record row : query.fetch()) {
            sums[Layer.valueOf(row.get(0, String.class)).ordinal()] = row.get(1, BigDecimal.class).longValueExact();
        }
        return sums;
    }

    /**
     * Debit and credit totals of the merchant's postings per currency and layer, optionally only
     * those with {@code effective_at <= asOf} (FR-1.8): {@code [debits, credits]}, both positive.
     */
    public Map<CurrencyCode, Map<Layer, long[]>> trialBalanceSums(Optional<Instant> asOf, MerchantId merchant) {
        var query = dsl.select(POSTINGS.CURRENCY, POSTINGS.LAYER,
                        DSL.sum(DSL.when(POSTINGS.AMOUNT_MINOR.gt(0L), POSTINGS.AMOUNT_MINOR).otherwise(0L)),
                        DSL.sum(DSL.when(POSTINGS.AMOUNT_MINOR.lt(0L), DSL.abs(POSTINGS.AMOUNT_MINOR)).otherwise(0L)))
                .from(POSTINGS)
                .join(JOURNAL_ENTRIES).on(JOURNAL_ENTRIES.ID.eq(POSTINGS.ENTRY_ID));
        Condition condition = DSL.noCondition();
        if (merchant != null) {
            condition = condition.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        if (asOf.isPresent()) {
            condition = condition.and(POSTINGS.EFFECTIVE_AT.le(offsetDateTime(asOf.get())));
        }
        Map<CurrencyCode, Map<Layer, long[]>> sums = new LinkedHashMap<>();
        for (Record row : query.where(condition).groupBy(POSTINGS.CURRENCY, POSTINGS.LAYER).fetch()) {
            long[] pair = sums
                    .computeIfAbsent(CurrencyCode.valueOf(row.get(0, String.class)),
                            currency -> new LinkedHashMap<>())
                    .computeIfAbsent(Layer.valueOf(row.get(1, String.class)), layer -> new long[2]);
            pair[0] = row.get(2, BigDecimal.class).longValueExact();
            pair[1] = row.get(3, BigDecimal.class).longValueExact();
        }
        return sums;
    }

    /** Per-account signed sums recomputed from the raw postings: {@code [posted, pending, encumbered]}. */
    public Map<AccountId, long[]> recomputedSums(MerchantId merchant) {
        var query = dsl.select(POSTINGS.ACCOUNT_ID, POSTINGS.LAYER, DSL.sum(POSTINGS.AMOUNT_MINOR))
                .from(POSTINGS)
                .join(JOURNAL_ENTRIES).on(JOURNAL_ENTRIES.ID.eq(POSTINGS.ENTRY_ID));
        Condition condition = DSL.noCondition();
        if (merchant != null) {
            condition = condition.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        Map<AccountId, long[]> sums = new LinkedHashMap<>();
        for (Record row : query.where(condition).groupBy(POSTINGS.ACCOUNT_ID, POSTINGS.LAYER).fetch()) {
            long[] layerSums = sums.computeIfAbsent(new AccountId(row.get(0, String.class)),
                    account -> new long[Layer.values().length]);
            layerSums[Layer.valueOf(row.get(1, String.class)).ordinal()] = row.get(2, BigDecimal.class).longValueExact();
        }
        return sums;
    }

    /** Entries whose postings do not sum to zero per currency and layer; the trigger makes this empty. */
    public List<EntryId> unbalancedEntries(MerchantId merchant) {
        var query = dsl.select(POSTINGS.ENTRY_ID)
                .from(POSTINGS)
                .join(JOURNAL_ENTRIES).on(JOURNAL_ENTRIES.ID.eq(POSTINGS.ENTRY_ID));
        Condition condition = DSL.noCondition();
        if (merchant != null) {
            condition = condition.and(JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value()));
        }
        return query.where(condition)
                .groupBy(POSTINGS.ENTRY_ID, POSTINGS.CURRENCY, POSTINGS.LAYER)
                .having(DSL.sum(POSTINGS.AMOUNT_MINOR).ne(BigDecimal.ZERO))
                .fetch(POSTINGS.ENTRY_ID)
                .stream()
                .map(EntryId::new)
                .toList();
    }

    /** Number of entries in the merchant's journal. */
    public long countEntries(MerchantId merchant) {
        Condition condition = merchant == null
                ? DSL.noCondition()
                : JOURNAL_ENTRIES.MERCHANT_ID.eq(merchant.value());
        return dsl.selectCountLarge().from(JOURNAL_ENTRIES).where(condition).fetchOne(0, Long.class);
    }

    /** All postings of the given entries, ordered by their internal id, which preserves insertion order. */
    private Map<String, List<Posting>> postingsFor(List<String> entryIds) {
        if (entryIds.isEmpty()) {
            return Map.of();
        }
        Map<String, List<Posting>> byEntry = new LinkedHashMap<>();
        for (Record row : dsl.selectFrom(POSTINGS)
                .where(POSTINGS.ENTRY_ID.in(entryIds))
                .orderBy(POSTINGS.ID.asc())
                .fetch()) {
            byEntry.computeIfAbsent(row.get(POSTINGS.ENTRY_ID), id -> new ArrayList<>())
                    .add(new Posting(new EntryId(row.get(POSTINGS.ENTRY_ID)),
                            new AccountId(row.get(POSTINGS.ACCOUNT_ID)),
                            row.get(POSTINGS.AMOUNT_MINOR),
                            CurrencyCode.valueOf(row.get(POSTINGS.CURRENCY)),
                            Layer.valueOf(row.get(POSTINGS.LAYER)),
                            row.get(POSTINGS.EFFECTIVE_AT).toInstant()));
        }
        return byEntry;
    }

    static JournalEntry toEntry(Record row, List<Posting> postings) {
        return new JournalEntry(
                new EntryId(row.get(JOURNAL_ENTRIES.ID)),
                EntryType.valueOf(row.get(JOURNAL_ENTRIES.TYPE)),
                row.get(JOURNAL_ENTRIES.DESCRIPTION),
                row.get(JOURNAL_ENTRIES.EFFECTIVE_AT).toInstant(),
                row.get(JOURNAL_ENTRIES.CREATED_AT).toInstant(),
                Optional.ofNullable(row.get(JOURNAL_ENTRIES.REVERSES_ENTRY_ID)).map(EntryId::new),
                row.get(JOURNAL_ENTRIES.REVERSAL_REASON),
                row.get(JOURNAL_ENTRIES.FORCED),
                LedgerJson.fromJsonb(row.get(JOURNAL_ENTRIES.METADATA)),
                postings);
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
