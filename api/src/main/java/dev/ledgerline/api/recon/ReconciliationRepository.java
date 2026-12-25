package dev.ledgerline.api.recon;

import static dev.ledgerline.db.jooq.Tables.DISPUTES;
import static dev.ledgerline.db.jooq.Tables.MONEY_REQUESTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYOUTS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.RECON_BREAKS;
import static dev.ledgerline.db.jooq.Tables.RECON_RUNS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;
import static dev.ledgerline.db.jooq.Tables.SETTLEMENT_RECORDS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

/**
 * The jOOQ persistence of the reconciliation workstream (FR-1.24): run rows, the imported
 * settlement records and the breaks. It never touches the append-only journal tables; the ledger
 * side of a match is read from {@code processor_attempts}, {@code payment_intents},
 * {@code refunds}, {@code payouts} and {@code disputes}, and the only writes are the settlement
 * bookkeeping columns of those tables plus the reconciliation tables themselves.
 *
 * <p>{@link #claimRun} is the run's database guard: a concurrent
 * second run of the same type and date waits for the first to commit and then gets its row, so two of
 * them can never both import and settle the same file.
 */
@Component
class ReconciliationRepository {

    private static final String RECON_RUN_CURSOR_PREFIX = "rr:";
    private static final String RECON_BREAK_CURSOR_PREFIX = "brk:";
    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 100;

    private final DSLContext dsl;
    private final IdGenerator ids;

    ReconciliationRepository(DSLContext dsl, IdGenerator ids) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.ids = Objects.requireNonNull(ids, "ids");
    }

    /**
     * Creates the date's run of this type or, when it already has one, returns that run's id. The card
     * processor and the bank rail send a file each, so a date can have one run of either type.
     */
    String claimRun(ReconRunType type, LocalDate settlementDate, String fileSha256, Instant now) {
        dsl.insertInto(RECON_RUNS)
                .columns(RECON_RUNS.ID, RECON_RUNS.SETTLEMENT_DATE, RECON_RUNS.RUN_TYPE, RECON_RUNS.STATUS,
                        RECON_RUNS.FILE_SHA256, RECON_RUNS.STARTED_AT)
                .values(ids.next("rr"), settlementDate, type.wireName(), "running", fileSha256, offsetDateTime(now))
                // names no index, so it works with whichever unique rule the table has; the insert
                // waits for a concurrent run of the same date to commit or roll back
                .onConflictDoNothing()
                .execute();
        // a separate statement, so it sees the row that run committed; the lock keeps it to one run
        String id = dsl.select(RECON_RUNS.ID).from(RECON_RUNS)
                .where(RECON_RUNS.SETTLEMENT_DATE.eq(settlementDate))
                .and(RECON_RUNS.RUN_TYPE.eq(type.wireName()))
                .forUpdate()
                .fetchOne(RECON_RUNS.ID);
        return Objects.requireNonNull(id, "the date must have a run after claiming it");
    }

    Optional<ReconRun> findRun(String id) {
        Record row = dsl.selectFrom(RECON_RUNS).where(RECON_RUNS.ID.eq(id)).fetchOne();
        return row == null ? Optional.empty() : Optional.of(run(row));
    }

    Page<ReconRun> listRuns(Cursor cursor, int limit) {
        requireLimit(limit);
        Condition condition = DSL.noCondition();
        if (!cursor.isNone()) {
            RunCursor decoded = decodeRunCursor(cursor.value());
            condition = DSL.row(RECON_RUNS.SETTLEMENT_DATE, RECON_RUNS.ID)
                    .lt(decoded.settlementDate(), decoded.id());
        }
        List<Record> rows = dsl.selectFrom(RECON_RUNS)
                .where(condition)
                .orderBy(RECON_RUNS.SETTLEMENT_DATE.desc(), RECON_RUNS.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean more = rows.size() > limit;
        List<Record> page = more ? rows.subList(0, limit) : rows;
        List<ReconRun> runs = page.stream().map(ReconciliationRepository::run).toList();
        return more
                ? Page.of(runs, Cursor.of(encodeRunCursor(runs.getLast())))
                : Page.last(runs);
    }

    /** One imported settlement record, with the position it occupied in the file. */
    String insertRecord(String runId, int recordNo,
                        dev.ledgerline.api.processor.ProcessorClient.SettlementRecord record, LocalDate settlementDate) {
        String id = ids.next("str");
        dsl.insertInto(SETTLEMENT_RECORDS)
                .columns(SETTLEMENT_RECORDS.ID, SETTLEMENT_RECORDS.RUN_ID, SETTLEMENT_RECORDS.RECORD_NO,
                        SETTLEMENT_RECORDS.SETTLEMENT_DATE, SETTLEMENT_RECORDS.RECORD_TYPE,
                        SETTLEMENT_RECORDS.PROCESSOR_REF, SETTLEMENT_RECORDS.IDEMPOTENCY_KEY,
                        SETTLEMENT_RECORDS.LEDGERLINE_OBJECT_ID, SETTLEMENT_RECORDS.MERCHANT_REF,
                        SETTLEMENT_RECORDS.CURRENCY, SETTLEMENT_RECORDS.GROSS_MINOR,
                        SETTLEMENT_RECORDS.PROCESSOR_FEE_MINOR, SETTLEMENT_RECORDS.NET_MINOR,
                        SETTLEMENT_RECORDS.OCCURRED_AT)
                .values(id, runId, recordNo, settlementDate, record.recordType(), record.processorRef(),
                        record.idempotencyKey(), record.ledgerlineObjectId(), record.merchantRef(),
                        record.currency().name(), record.grossMinor(), record.processorFeeMinor(),
                        record.netMinor(), offsetDateTime(record.occurredAt()))
                .execute();
        return id;
    }

    /**
     * Marks a charge settled under the settled-entry-column guard (FR-1.12). A zero-row update
     * means another writer settled the intent first; the caller turns that into a retried run.
     */
    boolean settleCharge(String paymentIntentId, String entryId) {
        return dsl.update(PAYMENT_INTENTS)
                .set(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID, entryId)
                .where(PAYMENT_INTENTS.ID.eq(paymentIntentId))
                .and(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID.isNull())
                .execute() == 1;
    }

    /** Marks a refund settled under the same conditional-update guard. */
    boolean settleRefund(String refundId, String entryId) {
        return dsl.update(REFUNDS)
                .set(REFUNDS.SETTLEMENT_ENTRY_ID, entryId)
                .where(REFUNDS.ID.eq(refundId))
                .and(REFUNDS.SETTLEMENT_ENTRY_ID.isNull())
                .execute() == 1;
    }

    /** Marks an accepted money request settled under the same conditional-update guard. */
    boolean settleMoneyRequest(String moneyRequestId, String entryId, Instant now) {
        return dsl.update(MONEY_REQUESTS)
                .set(MONEY_REQUESTS.POSTED_ENTRY_ID, entryId)
                .set(MONEY_REQUESTS.UPDATED_AT, offsetDateTime(now))
                .where(MONEY_REQUESTS.ID.eq(moneyRequestId))
                .and(MONEY_REQUESTS.POSTED_ENTRY_ID.isNull())
                .execute() == 1;
    }

    /** Records the entry the settlement record was matched to, the one verdict set once per row. */
    void markRecordMatched(String recordId, String entryId) {
        dsl.update(SETTLEMENT_RECORDS)
                .set(SETTLEMENT_RECORDS.MATCHED_ENTRY_ID, entryId)
                .where(SETTLEMENT_RECORDS.ID.eq(recordId))
                .execute();
    }

    String insertBreak(String runId, String recordId, ReconBreakType type, String processorRef,
                       String ledgerObjectId, String settlementSideJson, String ledgerSideJson, String detail) {
        String id = ids.next("brk");
        dsl.insertInto(RECON_BREAKS)
                .columns(RECON_BREAKS.ID, RECON_BREAKS.RUN_ID, RECON_BREAKS.RECORD_ID, RECON_BREAKS.TYPE,
                        RECON_BREAKS.PROCESSOR_REF, RECON_BREAKS.LEDGER_OBJECT_ID, RECON_BREAKS.SETTLEMENT_SIDE,
                        RECON_BREAKS.LEDGER_SIDE, RECON_BREAKS.DETAIL)
                .values(id, runId, recordId, type.name(), processorRef, ledgerObjectId,
                        jsonb(settlementSideJson), jsonb(ledgerSideJson), detail)
                .execute();
        return id;
    }

    void completeRun(String runId, int matchedCount, Map<ReconBreakType, Integer> breaksByType,
                     String summaryJson, Instant completedAt) {
        dsl.update(RECON_RUNS)
                .set(RECON_RUNS.STATUS, "completed")
                .set(RECON_RUNS.MATCHED_COUNT, matchedCount)
                .set(RECON_RUNS.BREAKS_COUNT, breaksByType.values().stream().mapToInt(Integer::intValue).sum())
                .set(RECON_RUNS.SUMMARY, jsonb(summaryJson))
                .set(RECON_RUNS.COMPLETED_AT, offsetDateTime(completedAt))
                .where(RECON_RUNS.ID.eq(runId))
                .execute();
    }

    Page<ReconBreak> listBreaks(String runId, Optional<ReconBreakType> type, Cursor cursor, int limit) {
        requireLimit(limit);
        Condition condition = RECON_BREAKS.RUN_ID.eq(runId);
        if (type.isPresent()) {
            condition = condition.and(RECON_BREAKS.TYPE.eq(type.get().name()));
        }
        if (!cursor.isNone()) {
            condition = condition.and(RECON_BREAKS.ID.gt(decodeBreakCursor(cursor.value())));
        }
        List<Record> rows = dsl.selectFrom(RECON_BREAKS)
                .where(condition)
                .orderBy(RECON_BREAKS.ID.asc())
                .limit(limit + 1)
                .fetch();
        boolean more = rows.size() > limit;
        List<Record> page = more ? rows.subList(0, limit) : rows;
        List<ReconBreak> breaks = page.stream().map(ReconciliationRepository::break_).toList();
        return more
                ? Page.of(breaks, Cursor.of(encodeBreakCursor(breaks.getLast().id())))
                : Page.last(breaks);
    }

    /** Every break of one run, in classification order, for the CSV export. */
    List<ReconBreak> allBreaks(String runId) {
        return dsl.selectFrom(RECON_BREAKS)
                .where(RECON_BREAKS.RUN_ID.eq(runId))
                .orderBy(RECON_BREAKS.ID.asc())
                .fetch()
                .stream()
                .map(ReconciliationRepository::break_)
                .toList();
    }

    /** One CSV export row per break: the settlement file's columns plus the classification. */
    List<ReconBreakCsvRow> breakCsvRows(String runId) {
        LocalDate settlementDate = dsl.select(RECON_RUNS.SETTLEMENT_DATE).from(RECON_RUNS)
                .where(RECON_RUNS.ID.eq(runId)).fetchOne(RECON_RUNS.SETTLEMENT_DATE);
        return dsl.selectFrom(RECON_BREAKS)
                .where(RECON_BREAKS.RUN_ID.eq(runId))
                .orderBy(RECON_BREAKS.ID.asc())
                .fetch()
                .stream()
                .map(row -> {
                    ReconJson.Sides sides = ReconJson.readSides(row.get(RECON_BREAKS.SETTLEMENT_SIDE),
                            row.get(RECON_BREAKS.LEDGER_SIDE));
                    Long gross = sides.settlementGrossMinor() != null ? sides.settlementGrossMinor()
                            : sides.ledgerGrossMinor();
                    return new ReconBreakCsvRow(row.get(RECON_BREAKS.TYPE), settlementDate, sides.recordType(),
                            row.get(RECON_BREAKS.PROCESSOR_REF), sides.idempotencyKey(),
                            row.get(RECON_BREAKS.LEDGER_OBJECT_ID) != null
                                    ? row.get(RECON_BREAKS.LEDGER_OBJECT_ID) : sides.ledgerlineObjectId(),
                            sides.currency() == null ? null : sides.currency().name(), gross,
                            sides.processorFeeMinor(), sides.netMinor(), sides.occurredAt());
                })
                .toList();
    }

    /** The settlement record that matched this processor reference in another run, if any. */
    Optional<PreviousMatch> previousMatch(String recordType, String processorRef, String currentRunId) {
        Record row = dsl.select(SETTLEMENT_RECORDS.PROCESSOR_FEE_MINOR, SETTLEMENT_RECORDS.GROSS_MINOR,
                        SETTLEMENT_RECORDS.CURRENCY, SETTLEMENT_RECORDS.MATCHED_ENTRY_ID)
                .from(SETTLEMENT_RECORDS)
                .where(SETTLEMENT_RECORDS.RECORD_TYPE.eq(recordType)
                        .and(SETTLEMENT_RECORDS.PROCESSOR_REF.eq(processorRef))
                        .and(SETTLEMENT_RECORDS.RUN_ID.ne(currentRunId))
                        .and(SETTLEMENT_RECORDS.MATCHED_ENTRY_ID.isNotNull()))
                .orderBy(SETTLEMENT_RECORDS.ID.desc())
                .limit(1)
                .fetchOne();
        return row == null ? Optional.empty() : Optional.of(new PreviousMatch(
                row.get(SETTLEMENT_RECORDS.GROSS_MINOR),
                row.get(SETTLEMENT_RECORDS.PROCESSOR_FEE_MINOR),
                CurrencyCode.valueOf(row.get(SETTLEMENT_RECORDS.CURRENCY)),
                row.get(SETTLEMENT_RECORDS.MATCHED_ENTRY_ID)));
    }

    /** The money requests accepted on one UTC business date, whatever their settlement state. */
    List<LedgerItem> moneyRequestsOf(LocalDate businessDate) {
        return dsl.selectFrom(MONEY_REQUESTS)
                // the rail's own time of the acceptance, which is what puts it in that day's file
                .where(MONEY_REQUESTS.STATUS.eq("accepted")
                        .and(MONEY_REQUESTS.RESOLVED_AT.ge(offsetDateTime(
                                businessDate.atStartOfDay(ZoneOffset.UTC).toInstant())))
                        .and(MONEY_REQUESTS.RESOLVED_AT.lt(offsetDateTime(
                                businessDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()))))
                .orderBy(MONEY_REQUESTS.RESOLVED_AT.asc(), MONEY_REQUESTS.ID.asc())
                .fetch(ReconciliationRepository::moneyRequestItem);
    }

    /** The accepted money request with the rail's reference. */
    Optional<LedgerItem> findMoneyRequest(String railRef) {
        return dsl.selectFrom(MONEY_REQUESTS)
                .where(MONEY_REQUESTS.RAIL_REF.eq(railRef).and(MONEY_REQUESTS.STATUS.eq("accepted")))
                .fetchOptional(ReconciliationRepository::moneyRequestItem);
    }

    private static LedgerItem moneyRequestItem(Record row) {
        return new LedgerItem("money_request", row.get(MONEY_REQUESTS.ID), row.get(MONEY_REQUESTS.MERCHANT_ID),
                row.get(MONEY_REQUESTS.RAIL_REF), CurrencyCode.valueOf(row.get(MONEY_REQUESTS.CURRENCY)),
                row.get(MONEY_REQUESTS.AMOUNT_MINOR), 0L, row.get(MONEY_REQUESTS.ENTRY_ID),
                row.get(MONEY_REQUESTS.POSTED_ENTRY_ID) != null);
    }

    /** The card processor's ledger items of one UTC business date, whatever their settlement state. */
    List<LedgerItem> ledgerItemsOf(LocalDate businessDate) {
        OffsetDateTime start = offsetDateTime(businessDate.atStartOfDay(ZoneOffset.UTC).toInstant());
        OffsetDateTime end = offsetDateTime(businessDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());
        List<LedgerItem> items = new ArrayList<>();
        Map<String, LedgerItem> charges = new LinkedHashMap<>();
        for (Record row : dsl.selectFrom(PROCESSOR_ATTEMPTS
                .join(PAYMENT_INTENTS).on(PAYMENT_INTENTS.ID.eq(PROCESSOR_ATTEMPTS.OBJECT_ID)))
                .where(PROCESSOR_ATTEMPTS.KIND.eq("charge")
                        .and(PROCESSOR_ATTEMPTS.OUTCOME.eq("approved"))
                        .and(PROCESSOR_ATTEMPTS.CREATED_AT.ge(start))
                        .and(PROCESSOR_ATTEMPTS.CREATED_AT.lt(end)))
                .orderBy(PROCESSOR_ATTEMPTS.CREATED_AT.asc())
                .fetch()) {
            String objectId = row.get(PAYMENT_INTENTS.ID);
            charges.putIfAbsent(objectId, new LedgerItem("payment_intent", objectId,
                    row.get(PAYMENT_INTENTS.MERCHANT_ID), row.get(PROCESSOR_ATTEMPTS.PROCESSOR_REF),
                    CurrencyCode.valueOf(row.get(PAYMENT_INTENTS.CURRENCY)),
                    capturedGross(row), platformFee(row), row.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID),
                    row.get(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID) != null));
        }
        items.addAll(charges.values());
        for (Record row : dsl.selectFrom(REFUNDS)
                // an approved refund is the one the rail accepted and the ledger posted (K38: its
                // status is succeeded), so the processor reference and the entry identify it
                .where(REFUNDS.PROCESSOR_REF.isNotNull()
                        .and(REFUNDS.ENTRY_ID.isNotNull())
                        .and(REFUNDS.CREATED_AT.ge(start))
                        .and(REFUNDS.CREATED_AT.lt(end)))
                .orderBy(REFUNDS.CREATED_AT.asc())
                .fetch()) {
            items.add(new LedgerItem("refund", row.get(REFUNDS.ID), row.get(REFUNDS.MERCHANT_ID),
                    row.get(REFUNDS.PROCESSOR_REF), CurrencyCode.valueOf(row.get(REFUNDS.CURRENCY)),
                    row.get(REFUNDS.AMOUNT_MINOR), 0L, row.get(REFUNDS.ENTRY_ID),
                    row.get(REFUNDS.SETTLEMENT_ENTRY_ID) != null));
        }
        for (Record row : dsl.selectFrom(PAYOUTS)
                // a paid payout belongs to the UTC business date of the rail's resolution, which the
                // processor event carried into paid_at (K47), not to the moment the event consumer
                // applied it; a row the event never stamped falls back to its last update
                .where(PAYOUTS.STATUS.eq("paid")
                        .and(DSL.coalesce(PAYOUTS.PAID_AT, PAYOUTS.UPDATED_AT).ge(start))
                        .and(DSL.coalesce(PAYOUTS.PAID_AT, PAYOUTS.UPDATED_AT).lt(end)))
                .orderBy(DSL.coalesce(PAYOUTS.PAID_AT, PAYOUTS.UPDATED_AT).asc())
                .fetch()) {
            items.add(new LedgerItem("payout", row.get(PAYOUTS.ID), row.get(PAYOUTS.MERCHANT_ID),
                    row.get(PAYOUTS.PROCESSOR_REF), CurrencyCode.valueOf(row.get(PAYOUTS.CURRENCY)),
                    row.get(PAYOUTS.AMOUNT_MINOR), 0L, row.get(PAYOUTS.ENTRY_ID), false));
        }
        for (Record row : dsl.selectFrom(DISPUTES)
                .where(DISPUTES.OPENED_AT.ge(start).and(DISPUTES.OPENED_AT.lt(end)))
                .orderBy(DISPUTES.OPENED_AT.asc())
                .fetch()) {
            items.add(new LedgerItem("dispute", row.get(DISPUTES.ID), row.get(DISPUTES.MERCHANT_ID),
                    row.get(DISPUTES.PROCESSOR_DISPUTE_REF), CurrencyCode.valueOf(row.get(DISPUTES.CURRENCY)),
                    row.get(DISPUTES.AMOUNT_MINOR), 0L, row.get(DISPUTES.OPENED_ENTRY_ID), false));
        }
        for (Record row : dsl.selectFrom(DISPUTES)
                .where(DISPUTES.STATUS.eq("won")
                        .and(DISPUTES.RESOLVED_AT.ge(start))
                        .and(DISPUTES.RESOLVED_AT.lt(end)))
                .orderBy(DISPUTES.RESOLVED_AT.asc())
                .fetch()) {
            items.add(new LedgerItem("dispute_reversal", row.get(DISPUTES.ID), row.get(DISPUTES.MERCHANT_ID),
                    row.get(DISPUTES.PROCESSOR_DISPUTE_REF), CurrencyCode.valueOf(row.get(DISPUTES.CURRENCY)),
                    row.get(DISPUTES.AMOUNT_MINOR), 0L, row.get(DISPUTES.RESOLUTION_ENTRY_ID), false));
        }
        return items;
    }

    /** The approved charge the record names, by processor reference then by idempotency key. */
    Optional<LedgerItem> findCharge(String processorRef, String idempotencyKey) {
        Condition reference = PROCESSOR_ATTEMPTS.PROCESSOR_REF.eq(processorRef);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            reference = reference.or(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY.eq(idempotencyKey));
        }
        Record row = chargeRow(reference);
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(new LedgerItem("payment_intent", row.get(PAYMENT_INTENTS.ID),
                row.get(PAYMENT_INTENTS.MERCHANT_ID), row.get(PROCESSOR_ATTEMPTS.PROCESSOR_REF),
                CurrencyCode.valueOf(row.get(PAYMENT_INTENTS.CURRENCY)), capturedGross(row),
                platformFee(row), row.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID),
                row.get(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID) != null));
    }

    private Record chargeRow(Condition reference) {
        return dsl.selectFrom(PROCESSOR_ATTEMPTS
                .join(PAYMENT_INTENTS).on(PAYMENT_INTENTS.ID.eq(PROCESSOR_ATTEMPTS.OBJECT_ID)))
                .where(PROCESSOR_ATTEMPTS.KIND.eq("charge")
                        .and(PROCESSOR_ATTEMPTS.OUTCOME.eq("approved"))
                        .and(reference))
                .orderBy(PROCESSOR_ATTEMPTS.CREATED_AT.desc())
                .limit(1)
                .fetchOne();
    }

    /**
     * The approved refund the record names, by processor reference then by attempt key. An approved
     * refund is {@code succeeded} (K38), and the rail's reference plus the posted entry are still
     * what say the refund exists at the processor.
     */
    Optional<LedgerItem> findRefund(String processorRef, String idempotencyKey) {
        Record row = dsl.selectFrom(REFUNDS)
                .where(REFUNDS.PROCESSOR_REF.eq(processorRef).and(REFUNDS.ENTRY_ID.isNotNull()))
                .fetchOne();
        if (row == null && idempotencyKey != null && !idempotencyKey.isBlank()) {
            row = dsl.selectFrom(REFUNDS
                    .join(PROCESSOR_ATTEMPTS).on(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(REFUNDS.ID)))
                    .where(REFUNDS.ENTRY_ID.isNotNull()
                            .and(PROCESSOR_ATTEMPTS.KIND.eq("refund"))
                            .and(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY.eq(idempotencyKey)))
                    .fetchOne();
        }
        return row == null ? Optional.empty() : Optional.of(refundItem(row));
    }

    private static LedgerItem refundItem(Record row) {
        return new LedgerItem("refund", row.get(REFUNDS.ID), row.get(REFUNDS.MERCHANT_ID),
                row.get(REFUNDS.PROCESSOR_REF), CurrencyCode.valueOf(row.get(REFUNDS.CURRENCY)),
                row.get(REFUNDS.AMOUNT_MINOR), 0L, row.get(REFUNDS.ENTRY_ID),
                row.get(REFUNDS.SETTLEMENT_ENTRY_ID) != null);
    }

    /** The paid payout the record names, by processor reference then by attempt key. */
    Optional<LedgerItem> findPayout(String processorRef, String idempotencyKey) {
        Record row = dsl.selectFrom(PAYOUTS)
                .where(PAYOUTS.STATUS.eq("paid").and(PAYOUTS.PROCESSOR_REF.eq(processorRef)))
                .fetchOne();
        if (row == null && idempotencyKey != null && !idempotencyKey.isBlank()) {
            row = dsl.selectFrom(PAYOUTS
                    .join(PROCESSOR_ATTEMPTS).on(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(PAYOUTS.ID)))
                    .where(PAYOUTS.STATUS.eq("paid")
                            .and(PROCESSOR_ATTEMPTS.KIND.eq("payout"))
                            .and(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY.eq(idempotencyKey)))
                    .fetchOne();
        }
        return row == null ? Optional.empty() : Optional.of(new LedgerItem("payout", row.get(PAYOUTS.ID),
                row.get(PAYOUTS.MERCHANT_ID), row.get(PAYOUTS.PROCESSOR_REF),
                CurrencyCode.valueOf(row.get(PAYOUTS.CURRENCY)), row.get(PAYOUTS.AMOUNT_MINOR), 0L,
                row.get(PAYOUTS.ENTRY_ID), false));
    }

    /** The dispute the record names; a reversal must be won, an opening may be in any state. */
    Optional<LedgerItem> findDispute(String processorRef, boolean reversal) {
        Record row = dsl.selectFrom(DISPUTES)
                .where(DISPUTES.PROCESSOR_DISPUTE_REF.eq(processorRef))
                .fetchOne();
        if (row == null) {
            return Optional.empty();
        }
        if (reversal && !"won".equals(row.get(DISPUTES.STATUS))) {
            return Optional.empty();
        }
        return Optional.of(new LedgerItem(reversal ? "dispute_reversal" : "dispute",
                row.get(DISPUTES.ID), row.get(DISPUTES.MERCHANT_ID), row.get(DISPUTES.PROCESSOR_DISPUTE_REF),
                CurrencyCode.valueOf(row.get(DISPUTES.CURRENCY)), row.get(DISPUTES.AMOUNT_MINOR), 0L,
                reversal ? row.get(DISPUTES.RESOLUTION_ENTRY_ID) : row.get(DISPUTES.OPENED_ENTRY_ID), false));
    }

    /** The payer side of the capture: what the charge actually moved, from the intent's own row. */
    private static long capturedGross(Record row) {
        long captured = row.get(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR);
        return captured > 0 ? captured : row.get(PAYMENT_INTENTS.AMOUNT_MINOR);
    }

    /** The platform fee booked by the capture (FR-1.12), zero when the intent has no split yet. */
    private static long platformFee(Record row) {
        Long fee = row.get(PAYMENT_INTENTS.FEE_MINOR);
        return fee == null ? 0L : fee;
    }

    static OffsetDateTime offsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static JSONB jsonb(String json) {
        return json == null ? null : JSONB.valueOf(json);
    }

    private static void requireLimit(int limit) {
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between " + MIN_LIMIT + " and " + MAX_LIMIT);
        }
    }

    private static ReconRun run(Record row) {
        return new ReconRun(row.get(RECON_RUNS.ID), ReconRunType.fromWire(row.get(RECON_RUNS.RUN_TYPE)).orElseThrow(),
                row.get(RECON_RUNS.SETTLEMENT_DATE),
                row.get(RECON_RUNS.STATUS), row.get(RECON_RUNS.FILE_SHA256),
                row.get(RECON_RUNS.MATCHED_COUNT), ReconJson.breaksByType(row.get(RECON_RUNS.SUMMARY)),
                row.get(RECON_RUNS.STARTED_AT).toInstant(),
                instant(row.get(RECON_RUNS.COMPLETED_AT)));
    }

    private static ReconBreak break_(Record row) {
        ReconJson.Sides sides = ReconJson.readSides(row.get(RECON_BREAKS.SETTLEMENT_SIDE),
                row.get(RECON_BREAKS.LEDGER_SIDE));
        String ledgerlineObjectId = row.get(RECON_BREAKS.LEDGER_OBJECT_ID) != null
                ? row.get(RECON_BREAKS.LEDGER_OBJECT_ID) : sides.ledgerlineObjectId();
        return new ReconBreak(row.get(RECON_BREAKS.ID), row.get(RECON_BREAKS.RUN_ID),
                ReconBreakType.valueOf(row.get(RECON_BREAKS.TYPE)), sides.recordType(),
                row.get(RECON_BREAKS.PROCESSOR_REF), sides.idempotencyKey(), ledgerlineObjectId,
                sides.currency(), sides.settlementGrossMinor(), sides.ledgerGrossMinor(),
                row.get(RECON_BREAKS.DETAIL), sides.entryId());
    }

    private static String encodeRunCursor(ReconRun run) {
        return encode(RECON_RUN_CURSOR_PREFIX + run.settlementDate() + ":" + run.id());
    }

    private static RunCursor decodeRunCursor(String cursor) {
        String decoded = decode(cursor, RECON_RUN_CURSOR_PREFIX);
        int separator = decoded.lastIndexOf(':');
        if (separator < 0) {
            throw new IllegalArgumentException("invalid cursor");
        }
        try {
            return new RunCursor(LocalDate.parse(decoded.substring(0, separator)),
                    decoded.substring(separator + 1));
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("invalid cursor");
        }
    }

    private static String encodeBreakCursor(String id) {
        return encode(RECON_BREAK_CURSOR_PREFIX + id);
    }

    private static String decodeBreakCursor(String cursor) {
        return decode(cursor, RECON_BREAK_CURSOR_PREFIX);
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String cursor, String prefix) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!decoded.startsWith(prefix)) {
                throw new IllegalArgumentException("cursor does not name a reconciliation object");
            }
            return decoded.substring(prefix.length());
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("invalid cursor");
        }
    }

    private record RunCursor(LocalDate settlementDate, String id) {
    }

    /** What a prior run's matched record says about the same processor reference. */
    record PreviousMatch(long grossMinor, long processorFeeMinor, CurrencyCode currency, String entryId) {
    }

}
