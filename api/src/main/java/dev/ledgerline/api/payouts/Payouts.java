package dev.ledgerline.api.payouts;

import static dev.ledgerline.db.jooq.Tables.PAYOUTS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyConflictException;
import dev.ledgerline.api.ledger.Hold;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.LedgerHolds;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.processor.ProcessorClient;
import dev.ledgerline.api.processor.ProcessorClient.PayoutOutcome;
import dev.ledgerline.api.processor.ProcessorClientException;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.Page;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Payouts (FR-1.16): a manual {@code POST /v1/payouts} and the daily scheduler both compute the
 * merchant's available balance, encumber it with a hold, and hand the instruction to the simulated
 * bank rail.
 *
 * <p>Creation is one transaction that takes a Postgres advisory lock per (merchant, currency)
 * before it checks, computes, holds and inserts, with the unique
 * {@code (merchant_id, currency, payout_date)} index as the backstop: two concurrent runs produce
 * exactly one payout and one hold. The processor call runs <em>outside</em> any transaction
 * (FR-1.19) and carries the deterministic key {@code <payout id>:attempt_1}, so a submission that
 * is retried (by the recovery pass or by a concurrent caller) never pays twice. The call's outcome
 * moves the payout to {@code in_transit}; {@code payout.paid|failed} from the event feed is what
 * resolves it (decision K24, {@code PayoutEventListener}).
 */
@Component
public class Payouts {

    /** The chart-of-accounts code of the account a payout debits (FR-1.1). */
    public static final String MERCHANT_BALANCE_CODE = "merchant_balance";

    /** The chart-of-accounts code of the account a paid payout credits (FR-1.1). */
    public static final String PAYOUT_CLEARING_CODE = "payout_clearing";

    private static final Logger LOG = LoggerFactory.getLogger(Payouts.class);
    private static final int MAX_PAGE_SIZE = 100;

    private final DSLContext dsl;
    private final LedgerAccounts accounts;
    private final LedgerHolds holds;
    private final MerchantLedgers ledgers;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionHelper transactions;
    private final ProcessorClient processor;

    public Payouts(DSLContext dsl, LedgerAccounts accounts, LedgerHolds holds, MerchantLedgers ledgers,
            IdGenerator ids, Clock clock, TransactionHelper transactions, ProcessorClient processor) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.holds = Objects.requireNonNull(holds, "holds");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.processor = Objects.requireNonNull(processor, "processor");
    }

    /**
     * Creates the payout for today, encumbering {@code amountMinor} (or the whole available
     * balance when absent) with a hold. Nothing is sent to the rail here: the caller submits.
     *
     * @throws PayoutException `422 insufficient_funds` when there is nothing (or not enough)
     *     available, or `422 invalid_request` when a payout already exists for the UTC day
     */
    public Payout create(MerchantId merchant, CurrencyCode currency, Long amountMinor) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(currency, "currency");
        if (amountMinor != null && amountMinor < 1) {
            throw PayoutException.invalidRequest("amount_minor must be at least 1");
        }
        return ledgers.inRetryingTransaction(() -> createOnce(merchant, currency, amountMinor));
    }

    /**
     * Submits a created payout to the bank rail and applies the outcome, then runs
     * {@code onSubmitted} inside the final transaction (which is where a caller stores its
     * idempotency response, decision K12).
     */
    public <T> T submit(Payout payout, Function<Payout, T> onSubmitted) {
        Objects.requireNonNull(payout, "payout");
        Objects.requireNonNull(onSubmitted, "onSubmitted");
        PayoutOutcome outcome = processor.payout(new ProcessorClient.PayoutRequest(payout.id(),
                payout.amountMinor(), payout.currency(), payout.merchantId().value(), "Payout " + payout.id()),
                processorKey(payout.id()));
        return transactions.inTransaction(() -> {
            Payout submitted = recordSubmission(payout, outcome);
            recordAttemptOutcome(payout.id(), outcome);
            return onSubmitted.apply(submitted);
        });
    }

    /** Submits a created payout and returns its state after the rail accepted the instruction. */
    public Payout submit(Payout payout) {
        return submit(payout, submitted -> submitted);
    }

    /**
     * Re-drives payouts that were created but never submitted — a process that died between the
     * creation transaction and the rail call. Submitting again is safe: the rail is idempotent on
     * the deterministic key. One failure never blocks the rest of the batch.
     */
    public int submitPending(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be at least 1: " + batchSize);
        }
        List<Payout> pending = dsl.selectFrom(PAYOUTS)
                .where(PAYOUTS.STATUS.eq(PayoutStatus.PENDING.wireName()))
                .orderBy(PAYOUTS.CREATED_AT.asc(), PAYOUTS.ID.asc())
                .limit(batchSize)
                .fetch(Payouts::toPayout);
        int submitted = 0;
        for (Payout payout : pending) {
            try {
                submit(payout);
                submitted++;
            } catch (ProcessorClientException | PayoutException failure) {
                LOG.warn("could not submit pending payout {}; the next pass retries", payout.id(), failure);
            }
        }
        return submitted;
    }

    /** A payout for the daily scheduler: created and submitted, or empty when there is nothing to do. */
    public Optional<Payout> runScheduled(MerchantId merchant, CurrencyCode currency) {
        try {
            Payout payout = create(merchant, currency, null);
            return Optional.of(submit(payout));
        } catch (PayoutException nothingToDo) {
            LOG.debug("scheduled payout for {} in {} skipped: {}", merchant, currency, nothingToDo.getMessage());
            return Optional.empty();
        } catch (ConcurrencyConflictException conflicted) {
            LOG.debug("scheduled payout for {} in {} lost a concurrency race; the next pass retries",
                    merchant, currency);
            return Optional.empty();
        }
    }

    /** One payout, scoped to the merchant; another merchant's payout is not found (FR-1.22). */
    public Optional<Payout> find(MerchantId merchant, String id) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        Record row = dsl.selectFrom(PAYOUTS)
                .where(PAYOUTS.ID.eq(id).and(PAYOUTS.MERCHANT_ID.eq(merchant.value())))
                .fetchOne();
        return row == null ? Optional.empty() : Optional.of(toPayout(row));
    }

    /** One payout by id without a merchant scope, for the event consumer (the row owns its merchant). */
    public Optional<Payout> findAny(String id) {
        Objects.requireNonNull(id, "id");
        Record row = dsl.selectFrom(PAYOUTS).where(PAYOUTS.ID.eq(id)).fetchOne();
        return row == null ? Optional.empty() : Optional.of(toPayout(row));
    }

    /** One page of the merchant's payouts, newest first, filtered by status and currency. */
    public Page<Payout> list(MerchantId merchant, Optional<PayoutStatus> status, Optional<CurrencyCode> currency,
                             Cursor cursor, int limit) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(cursor, "cursor");
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_PAGE_SIZE + ": " + limit);
        }
        Condition condition = PAYOUTS.MERCHANT_ID.eq(merchant.value());
        if (status.isPresent()) {
            condition = condition.and(PAYOUTS.STATUS.eq(status.get().wireName()));
        }
        if (currency.isPresent()) {
            condition = condition.and(PAYOUTS.CURRENCY.eq(currency.get().name()));
        }
        if (!cursor.isNone()) {
            Payout cursorPayout = find(merchant, cursor.value())
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            condition = condition.and(DSL.row(PAYOUTS.CREATED_AT, PAYOUTS.ID)
                    .lt(OffsetDateTime.ofInstant(cursorPayout.createdAt(), ZoneOffset.UTC), cursorPayout.id()));
        }
        List<Record> rows = dsl.selectFrom(PAYOUTS)
                .where(condition)
                .orderBy(PAYOUTS.CREATED_AT.desc(), PAYOUTS.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean hasMore = rows.size() > limit;
        List<Record> page = hasMore ? rows.subList(0, limit) : rows;
        List<Payout> payouts = new ArrayList<>(page.size());
        for (Record row : page) {
            payouts.add(toPayout(row));
        }
        return hasMore ? Page.of(payouts, Cursor.of(payouts.getLast().id())) : Page.last(payouts);
    }

    /** The deterministic rail key of a payout's first submission (FR-1.14's pattern, decision K24). */
    public static String processorKey(String payoutId) {
        return payoutId + ":attempt_1";
    }

    /** The canonical (LATEST) representation a {@code payout.*} event carries. */
    public static Map<String, Object> canonicalObject(Payout payout) {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("id", payout.id());
        object.put("merchant_id", payout.merchantId().value());
        object.put("currency", payout.currency().name());
        object.put("amount_minor", payout.amountMinor());
        object.put("status", payout.status().wireName());
        object.put("payout_date", payout.payoutDate().toString());
        payout.processorRef().ifPresent(value -> object.put("processor_ref", value));
        payout.holdId().ifPresent(value -> object.put("hold_id", value));
        payout.entryId().ifPresent(value -> object.put("entry_id", value.value()));
        payout.failureCode().ifPresent(value -> object.put("failure_code", value));
        object.put("created_at", payout.createdAt().toString());
        payout.paidAt().ifPresent(value -> object.put("paid_at", value.toString()));
        return object;
    }

    private Payout createOnce(MerchantId merchant, CurrencyCode currency, Long amountMinor) {
        lockPayoutRun(merchant, currency);
        LocalDate payoutDate = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (findByDate(merchant, currency, payoutDate).isPresent()) {
            throw PayoutException.invalidRequest(
                    "A payout for " + currency + " on " + payoutDate + " already exists.");
        }
        Account balance = accounts.findByCode(merchant, MERCHANT_BALANCE_CODE, currency)
                .orElseThrow(() -> PayoutException.invalidRequest(
                        "This merchant has no " + MERCHANT_BALANCE_CODE + " account in " + currency + "."));
        long available = ledgers.engineForMerchant(merchant).balances(balance.id()).available();
        long amount = amountMinor == null ? available : amountMinor;
        if (amount <= 0) {
            throw PayoutException.insufficientFunds("Nothing is available to pay out in " + currency + ".");
        }
        if (amount > available) {
            throw PayoutException.insufficientFunds("A payout of " + amount + " exceeds the available balance of "
                    + available + " " + currency + ".");
        }

        String payoutId = ids.next("po");
        Hold hold = holds.place(merchant, balance.id(), amount, currency, Optional.empty(), "Payout " + payoutId);
        OffsetDateTime now = truncatedNow();
        dsl.insertInto(PAYOUTS)
                .columns(PAYOUTS.ID, PAYOUTS.MERCHANT_ID, PAYOUTS.CURRENCY, PAYOUTS.AMOUNT_MINOR,
                        PAYOUTS.PAYOUT_DATE, PAYOUTS.STATUS, PAYOUTS.HOLD_ID, PAYOUTS.CREATED_AT, PAYOUTS.UPDATED_AT)
                .values(payoutId, merchant.value(), currency.name(), amount, payoutDate,
                        PayoutStatus.PENDING.wireName(), hold.id().value(), now, now)
                .execute();
        dsl.insertInto(PROCESSOR_ATTEMPTS)
                .columns(PROCESSOR_ATTEMPTS.ID, PROCESSOR_ATTEMPTS.OBJECT_TYPE, PROCESSOR_ATTEMPTS.OBJECT_ID,
                        PROCESSOR_ATTEMPTS.KIND, PROCESSOR_ATTEMPTS.ATTEMPT_NO,
                        PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY, PROCESSOR_ATTEMPTS.OUTCOME,
                        PROCESSOR_ATTEMPTS.CREATED_AT)
                .values(ids.next("pa"), "payout", payoutId, "payout", 1, processorKey(payoutId), "pending", now)
                .execute();
        return findByDate(merchant, currency, payoutDate).orElseThrow();
    }

    /**
     * The whole check-compute-hold-insert sequence runs under this transaction-scoped lock, so two
     * concurrent runs for the same merchant and currency serialize instead of racing; the unique
     * {@code (merchant_id, currency, payout_date)} index rejects whatever still slips through.
     */
    private void lockPayoutRun(MerchantId merchant, CurrencyCode currency) {
        dsl.execute("select pg_advisory_xact_lock(hashtextextended(?::text, 0))",
                "payout:" + merchant.value() + ":" + currency.name());
    }

    private Optional<Payout> findByDate(MerchantId merchant, CurrencyCode currency, LocalDate payoutDate) {
        Record row = dsl.selectFrom(PAYOUTS)
                .where(PAYOUTS.MERCHANT_ID.eq(merchant.value())
                        .and(PAYOUTS.CURRENCY.eq(currency.name()))
                        .and(PAYOUTS.PAYOUT_DATE.eq(payoutDate)))
                .fetchOne();
        return row == null ? Optional.empty() : Optional.of(toPayout(row));
    }

    /**
     * Applies the rail's answer to the local row: the payout is {@code in_transit} once the rail
     * holds the instruction, and the terminal state arrives on the event feed (decision K24). The
     * guarded update makes a concurrent duplicate submission a no-op.
     */
    private Payout recordSubmission(Payout payout, PayoutOutcome outcome) {
        OffsetDateTime now = truncatedNow();
        dsl.update(PAYOUTS)
                .set(PAYOUTS.STATUS, PayoutStatus.IN_TRANSIT.wireName())
                .set(PAYOUTS.UPDATED_AT, now)
                .where(PAYOUTS.ID.eq(payout.id()).and(PAYOUTS.STATUS.eq(PayoutStatus.PENDING.wireName())))
                .execute();
        LOG.info("payout {} submitted with outcome {}", payout.id(), outcomeKind(outcome));
        return findAny(payout.id()).orElseThrow();
    }

    private void recordAttemptOutcome(String payoutId, PayoutOutcome outcome) {
        String key = processorKey(payoutId);
        switch (outcome) {
            case PayoutOutcome.Paid paid -> dsl.update(PROCESSOR_ATTEMPTS)
                    .set(PROCESSOR_ATTEMPTS.OUTCOME, "approved")
                    .set(PROCESSOR_ATTEMPTS.PROCESSOR_REF, paid.processorRef())
                    .set(PROCESSOR_ATTEMPTS.COMPLETED_AT, truncatedNow())
                    .where(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY.eq(key))
                    .execute();
            case PayoutOutcome.Failed failed -> dsl.update(PROCESSOR_ATTEMPTS)
                    .set(PROCESSOR_ATTEMPTS.OUTCOME, "declined")
                    .set(PROCESSOR_ATTEMPTS.DECLINE_CODE, failed.failureCode())
                    .set(PROCESSOR_ATTEMPTS.COMPLETED_AT, truncatedNow())
                    .where(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY.eq(key))
                    .execute();
            case PayoutOutcome.Unknown unknown when "pending".equals(unknown.errorClass()) -> dsl
                    .update(PROCESSOR_ATTEMPTS)
                    .set(PROCESSOR_ATTEMPTS.OUTCOME, "pending")
                    .where(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY.eq(key))
                    .execute();
            case PayoutOutcome.Unknown unknown -> dsl.update(PROCESSOR_ATTEMPTS)
                    .set(PROCESSOR_ATTEMPTS.OUTCOME, "unknown")
                    .set(PROCESSOR_ATTEMPTS.ERROR_CLASS, unknown.errorClass())
                    .where(PROCESSOR_ATTEMPTS.PROCESSOR_IDEMPOTENCY_KEY.eq(key))
                    .execute();
        }
    }

    private static String outcomeKind(PayoutOutcome outcome) {
        return switch (outcome) {
            case PayoutOutcome.Paid ignored -> "paid";
            case PayoutOutcome.Failed ignored -> "failed";
            case PayoutOutcome.Unknown unknown -> "unknown(" + unknown.errorClass() + ")";
        };
    }

    private OffsetDateTime truncatedNow() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static Payout toPayout(Record row) {
        return new Payout(
                row.get(PAYOUTS.ID),
                new MerchantId(row.get(PAYOUTS.MERCHANT_ID)),
                CurrencyCode.valueOf(row.get(PAYOUTS.CURRENCY)),
                row.get(PAYOUTS.AMOUNT_MINOR),
                PayoutStatus.fromWire(row.get(PAYOUTS.STATUS)).orElseThrow(),
                row.get(PAYOUTS.PAYOUT_DATE),
                Optional.ofNullable(row.get(PAYOUTS.HOLD_ID)),
                Optional.ofNullable(row.get(PAYOUTS.PROCESSOR_REF)),
                Optional.ofNullable(row.get(PAYOUTS.ENTRY_ID)).map(EntryId::new),
                Optional.ofNullable(row.get(PAYOUTS.FAILURE_CODE)),
                row.get(PAYOUTS.CREATED_AT).toInstant(),
                Optional.ofNullable(row.get(PAYOUTS.PAID_AT)).map(OffsetDateTime::toInstant));
    }
}
