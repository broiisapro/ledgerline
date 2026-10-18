package dev.ledgerline.api.ledger;

import static dev.ledgerline.db.jooq.Tables.HOLDS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.RejectionCode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Holds (FR-1.5). The money of a hold is always in the journal: placing one writes an
 * ENCUMBERED-layer entry between the account and the merchant's {@code holds_contra} account, and
 * releasing or capturing it writes the entry that ends it. The {@code holds} row is only the
 * mutable state (active/released/captured/expired) plus the links to those entries, so the
 * append-only journal stays the source of truth for every minor unit.
 *
 * <p>Capture atomically releases the encumbrance and moves the captured amount in one entry: the
 * ENCUMBERED postings reverse the hold while the POSTED postings transfer the captured amount from
 * the held account to the merchant's {@code processor_receivable} account, which is the pairing
 * the contract's example shows (the capture request has no destination parameter).
 *
 * <p>Every write runs in one transaction — the caller's when there is one (the idempotency filter
 * wraps mutating requests, decision K12), otherwise its own with the shared
 * {@link ConcurrencyRetryPolicy}. Concurrent releases or captures cannot double-post: the hold row
 * is updated {@code WHERE status = 'active'} inside the same transaction that writes the entry,
 * and the unique {@code reverses_entry_id} index is the journal's own backstop.
 */
@Component
public class LedgerHolds {

    private final DSLContext dsl;
    private final LedgerAccounts accounts;
    private final MerchantLedgers ledgers;
    private final IdGenerator ids;
    private final Clock clock;
    private final ConcurrencyRetryPolicy retryPolicy;
    private final TransactionHelper transactions;

    public LedgerHolds(DSLContext dsl, LedgerAccounts accounts, MerchantLedgers ledgers, IdGenerator ids, Clock clock,
            ConcurrencyRetryPolicy retryPolicy, TransactionHelper transactions) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.ledgers = Objects.requireNonNull(ledgers, "ledgers");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
    }

    /** Places a hold: an ENCUMBERED entry against the account and its {@code holds_contra}. */
    public Hold place(MerchantId merchant, AccountId accountId, long amountMinor, CurrencyCode currency,
                      Optional<Instant> expiresAt, String description) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(expiresAt, "expiresAt");
        return inCallerTransactionOrRetrying(
                () -> placeOnce(merchant, accountId, amountMinor, currency, expiresAt, description));
    }

    /** Releases an active hold with a reversing ENCUMBERED entry. */
    public Hold release(MerchantId merchant, HoldId id, String reason) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        return inCallerTransactionOrRetrying(() -> releaseOnce(merchant, requireActive(merchant, id),
                HoldState.RELEASED, reason == null || reason.isBlank() ? "Hold released" : reason));
    }

    /** Captures at most the held amount, releasing the encumbrance and posting the transfer. */
    public HoldCaptureResult capture(MerchantId merchant, HoldId id, Long amountMinor) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        return inCallerTransactionOrRetrying(() -> captureOnce(merchant, requireActive(merchant, id), amountMinor));
    }

    /**
     * Releases every active hold whose {@code expires_at} has passed, in one transaction. The claim
     * selects with {@code FOR UPDATE SKIP LOCKED}, so two instances (or two overlapping runs) each
     * release a disjoint set and a hold is never released twice.
     *
     * @return the number of holds released
     */
    public int releaseExpired(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be at least 1: " + batchSize);
        }
        return inCallerTransactionOrRetrying(() -> releaseExpiredOnce(batchSize));
    }

    /** One hold by id, scoped to the merchant. */
    public Optional<Hold> find(MerchantId merchant, HoldId id) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(id, "id");
        Record row = dsl.selectFrom(HOLDS)
                .where(HOLDS.ID.eq(id.value()).and(HOLDS.MERCHANT_ID.eq(merchant.value())))
                .fetchOne();
        return row == null ? Optional.empty() : Optional.of(toHold(row));
    }

    /** One page of the merchant's holds, newest first, filtered by account and state. */
    public Page<Hold> list(MerchantId merchant, Optional<AccountId> accountId, Optional<HoldState> state,
                           Cursor cursor, int limit) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(cursor, "cursor");
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100: " + limit);
        }
        Condition condition = HOLDS.MERCHANT_ID.eq(merchant.value());
        if (accountId.isPresent()) {
            condition = condition.and(HOLDS.ACCOUNT_ID.eq(accountId.get().value()));
        }
        if (state.isPresent()) {
            condition = condition.and(HOLDS.STATUS.eq(state.get().wireName()));
        }
        if (!cursor.isNone()) {
            Hold cursorHold = find(merchant, new HoldId(cursor.value()))
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            condition = condition.and(DSL.row(HOLDS.CREATED_AT, HOLDS.ID)
                    .lt(LedgerWriter.offsetDateTime(cursorHold.createdAt()), cursorHold.id().value()));
        }
        List<Record> rows = dsl.selectFrom(HOLDS)
                .where(condition)
                .orderBy(HOLDS.CREATED_AT.desc(), HOLDS.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean hasMore = rows.size() > limit;
        List<Record> page = hasMore ? rows.subList(0, limit) : rows;
        List<Hold> holds = new ArrayList<>(page.size());
        for (Record row : page) {
            holds.add(toHold(row));
        }
        return hasMore ? Page.of(holds, Cursor.of(holds.getLast().id().value())) : Page.last(holds);
    }

    private Hold placeOnce(MerchantId merchant, AccountId accountId, long amountMinor, CurrencyCode currency,
                           Optional<Instant> expiresAt, String description) {
        Account account = accounts.find(merchant, accountId)
                .orElseThrow(() -> HoldException.notFound("No ledger account " + accountId + " for this merchant."));
        Account contra = accounts.findByCode(merchant, ChartOfAccounts.HOLDS_CONTRA, account.currency())
                .orElseThrow(() -> new IllegalStateException("merchant " + merchant + " has no holds_contra account in "
                        + account.currency()));

        // The full available-balance guard of FR-1.6 applies to the account the hold encumbers; the
        // holds_contra side is bookkeeping whose own available is meaningless (it is exactly the
        // negative of the merchant's encumbrances), so the entry itself is posted unguarded and the
        // check below is the guard. A stale read cannot leak: the unguarded post's versioned
        // projection update turns it into a conflict, and the retry re-runs this check.
        long availableAfter = ledgers.engineForMerchant(merchant).balances(accountId).available() - amountMinor;
        if (availableAfter < -account.overdraftLimitMinor()) {
            throw HoldException.rejected(RejectionCode.INSUFFICIENT_FUNDS, "hold of " + amountMinor + " "
                    + currency + " would take account " + accountId + " (" + account.code()
                    + ") below its overdraft limit of " + account.overdraftLimitMinor() + " " + currency);
        }

        EntryRequest request = new EntryRequest(EntryType.HOLD,
                description == null || description.isBlank()
                        ? "Hold of " + amountMinor + " " + currency
                        : description,
                List.of(new PostingRequest(accountId, amountMinor, currency, Layer.ENCUMBERED),
                        new PostingRequest(contra.id(), -amountMinor, currency, Layer.ENCUMBERED)),
                Optional.empty(), Map.of());
        JournalEntry entry = posted(ledgers.engineForMerchant(merchant).postWithoutFundsGuard(request));

        HoldId holdId = new HoldId(ids.next("hl"));
        Instant now = truncatedNow();
        dsl.insertInto(HOLDS)
                .set(HOLDS.ID, holdId.value())
                .set(HOLDS.MERCHANT_ID, merchant.value())
                .set(HOLDS.ACCOUNT_ID, accountId.value())
                .set(HOLDS.CURRENCY, currency.name())
                .set(HOLDS.AMOUNT_MINOR, amountMinor)
                .set(HOLDS.STATUS, HoldState.ACTIVE.wireName())
                .set(HOLDS.EXPIRES_AT, expiresAt.map(LedgerWriter::offsetDateTime).orElse(null))
                .set(HOLDS.HOLD_ENTRY_ID, entry.id().value())
                .set(HOLDS.CREATED_AT, LedgerWriter.offsetDateTime(now))
                .set(HOLDS.UPDATED_AT, LedgerWriter.offsetDateTime(now))
                .execute();
        return find(merchant, holdId).orElseThrow();
    }

    private Hold releaseOnce(MerchantId merchant, Hold hold, HoldState target, String reason) {
        Account contra = contraFor(merchant, hold.currency());
        EntryRequest request = new EntryRequest(EntryType.HOLD_RELEASE, reason,
                List.of(new PostingRequest(hold.accountId(), -hold.amountMinor(), hold.currency(), Layer.ENCUMBERED),
                        new PostingRequest(contra.id(), hold.amountMinor(), hold.currency(), Layer.ENCUMBERED)),
                Optional.of(hold.entryId()), Map.of());
        // The release restores the state the hold encumbered and is never subject to the funds
        // guard: the only legal path out of a hold must not be rejectable.
        JournalEntry entry = posted(ledgers.engineForMerchant(merchant).postWithoutFundsGuard(request));
        Instant now = truncatedNow();
        int updated = dsl.update(HOLDS)
                .set(HOLDS.STATUS, target.wireName())
                .set(HOLDS.RELEASE_ENTRY_ID, entry.id().value())
                .set(HOLDS.RELEASED_AT, LedgerWriter.offsetDateTime(now))
                .set(HOLDS.UPDATED_AT, LedgerWriter.offsetDateTime(now))
                .where(HOLDS.ID.eq(hold.id().value()).and(HOLDS.STATUS.eq(HoldState.ACTIVE.wireName())))
                .execute();
        if (updated == 0) {
            throw HoldException.notActive(hold.id(), hold.state());
        }
        return find(merchant, hold.id()).orElseThrow();
    }

    private HoldCaptureResult captureOnce(MerchantId merchant, Hold hold, Long amountMinor) {
        long captured = amountMinor == null ? hold.amountMinor() : amountMinor;
        if (captured > hold.amountMinor()) {
            throw HoldException.amountExceedsHeld(captured, hold.amountMinor());
        }
        Account contra = contraFor(merchant, hold.currency());
        Account receivable = accounts.findByCode(merchant, ChartOfAccounts.PROCESSOR_RECEIVABLE, hold.currency())
                .orElseThrow(() -> new IllegalStateException("merchant " + merchant
                        + " has no processor_receivable account in " + hold.currency()));

        // One entry does both halves: the ENCUMBERED postings reverse the hold, the POSTED postings
        // move the captured amount to the receivable, and the whole entry is the hold's release and
        // capture entry (the contract's example shows the same id for both).
        EntryRequest request = new EntryRequest(EntryType.TRANSFER, "Capture of hold " + hold.id(),
                List.of(new PostingRequest(receivable.id(), captured, hold.currency(), Layer.POSTED),
                        new PostingRequest(hold.accountId(), -captured, hold.currency(), Layer.POSTED),
                        new PostingRequest(hold.accountId(), -hold.amountMinor(), hold.currency(), Layer.ENCUMBERED),
                        new PostingRequest(contra.id(), hold.amountMinor(), hold.currency(), Layer.ENCUMBERED)),
                Optional.of(hold.entryId()), Map.of());
        JournalEntry entry = posted(ledgers.engineForMerchant(merchant).post(request));

        Instant now = truncatedNow();
        int updated = dsl.update(HOLDS)
                .set(HOLDS.STATUS, HoldState.CAPTURED.wireName())
                .set(HOLDS.RELEASE_ENTRY_ID, entry.id().value())
                .set(HOLDS.CAPTURE_ENTRY_ID, entry.id().value())
                .set(HOLDS.CAPTURED_AMOUNT_MINOR, captured)
                .set(HOLDS.CAPTURED_AT, LedgerWriter.offsetDateTime(now))
                .set(HOLDS.UPDATED_AT, LedgerWriter.offsetDateTime(now))
                .where(HOLDS.ID.eq(hold.id().value()).and(HOLDS.STATUS.eq(HoldState.ACTIVE.wireName())))
                .execute();
        if (updated == 0) {
            throw HoldException.notActive(hold.id(), hold.state());
        }
        return new HoldCaptureResult(find(merchant, hold.id()).orElseThrow(), entry);
    }

    private int releaseExpiredOnce(int batchSize) {
        Instant now = truncatedNow();
        List<Record> claimed = dsl.selectFrom(HOLDS)
                .where(HOLDS.STATUS.eq(HoldState.ACTIVE.wireName())
                        .and(HOLDS.EXPIRES_AT.isNotNull())
                        .and(HOLDS.EXPIRES_AT.le(LedgerWriter.offsetDateTime(now))))
                .orderBy(HOLDS.EXPIRES_AT.asc())
                .limit(batchSize)
                .forUpdate()
                .skipLocked()
                .fetch();
        for (Record row : claimed) {
            Hold hold = toHold(row);
            MerchantId merchant = new MerchantId(row.get(HOLDS.MERCHANT_ID));
            releaseOnce(merchant, hold, HoldState.EXPIRED, "Hold expired");
        }
        return claimed.size();
    }

    private Hold requireActive(MerchantId merchant, HoldId id) {
        Hold hold = find(merchant, id)
                .orElseThrow(() -> HoldException.notFound("No hold " + id + " for this merchant."));
        if (hold.state() != HoldState.ACTIVE) {
            throw HoldException.notActive(id, hold.state());
        }
        return hold;
    }

    private Account contraFor(MerchantId merchant, CurrencyCode currency) {
        return accounts.findByCode(merchant, ChartOfAccounts.HOLDS_CONTRA, currency)
                .orElseThrow(() -> new IllegalStateException("merchant " + merchant
                        + " has no holds_contra account in " + currency));
    }

    private static JournalEntry posted(PostResult result) {
        if (result instanceof PostResult.Rejected rejected) {
            throw HoldException.rejected(rejected.code(), rejected.detail());
        }
        return ((PostResult.Posted) result).entry();
    }

    /** The engine's pattern: join the caller's transaction, or own one with the retry policy. */
    private <T> T inCallerTransactionOrRetrying(java.util.function.Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return work.get();
        }
        return retryPolicy.retry(() -> transactions.inTransaction(work));
    }

    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static Hold toHold(Record row) {
        return new Hold(new HoldId(row.get(HOLDS.ID)),
                new AccountId(row.get(HOLDS.ACCOUNT_ID)),
                row.get(HOLDS.AMOUNT_MINOR),
                CurrencyCode.valueOf(row.get(HOLDS.CURRENCY)),
                HoldState.fromWire(row.get(HOLDS.STATUS)),
                LedgerWriter.instant(row.get(HOLDS.EXPIRES_AT)),
                new EntryId(row.get(HOLDS.HOLD_ENTRY_ID)),
                optionalEntry(row.get(HOLDS.RELEASE_ENTRY_ID)),
                optionalEntry(row.get(HOLDS.CAPTURE_ENTRY_ID)),
                row.get(HOLDS.CAPTURED_AMOUNT_MINOR),
                row.get(HOLDS.CREATED_AT).toInstant(),
                LedgerWriter.instant(row.get(HOLDS.RELEASED_AT)),
                LedgerWriter.instant(row.get(HOLDS.CAPTURED_AT)));
    }

    private static Optional<EntryId> optionalEntry(String value) {
        return Optional.ofNullable(value).map(EntryId::new);
    }

    /** A captured hold and the POSTED-layer entry the capture posted. */
    public record HoldCaptureResult(Hold hold, JournalEntry entry) {
    }
}
