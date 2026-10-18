package dev.ledgerline.api.ledger;

import static dev.ledgerline.db.jooq.Tables.ACCOUNT_BALANCES;
import static dev.ledgerline.db.jooq.Tables.ACCOUNTS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.BalanceMath;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryQuery;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryValidator;
import dev.ledgerline.core.IntegrityReport;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.Posting;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.RejectionCode;
import dev.ledgerline.core.TrialBalance;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The Postgres implementation of the {@link LedgerService} port, backed by the committed jOOQ
 * classes. The engine is the write path of FR-1.2, FR-1.6 and FR-1.17:
 *
 * <ul>
 *   <li>the entry and its postings are appended through {@link LedgerWriter}, the only class that
 *       touches the append-only tables;
 *   <li>every touched account's projection row is updated with
 *       {@code UPDATE … WHERE account_id = ? AND version = ?}, in ascending account-id order, and a
 *       zero-row update raises {@link ConcurrencyConflictException};
 *   <li>the whole transaction is retried with {@link ConcurrencyRetryPolicy} when the engine owns
 *       the transaction, and the conflict is propagated to the owner when it does not;
 *   <li>{@code effective_at} is {@code max(clock.now(), last_effective_at of every touched
 *       account)} so each account's history stays monotone (FR-1.7).
 * </ul>
 *
 * <p>The Spring bean is the tenant-agnostic engine; {@link MerchantLedgers#forMerchant(MerchantId)}
 * returns a merchant-scoped view in which every account reference is checked against the merchant,
 * so another merchant's account is reported as {@code UNKNOWN_ACCOUNT} and never as a 403
 * (decision K10).
 */
@Component
public class JooqLedgerService implements LedgerService {

    private final DSLContext dsl;
    private final LedgerWriter writer;
    private final Clock clock;
    private final ConcurrencyRetryPolicy retryPolicy;
    private final TransactionHelper transactions;
    private final IdGenerator ids;
    private final MeterRegistry metrics;
    private final MerchantId merchant;

    /** The tenant-agnostic engine bean; merchant-scoped instances come from {@link #forMerchant}. */
    @Autowired
    public JooqLedgerService(DSLContext dsl, LedgerWriter writer, Clock clock, ConcurrencyRetryPolicy retryPolicy,
                             TransactionHelper transactions, IdGenerator ids, MeterRegistry metrics) {
        this(dsl, writer, clock, retryPolicy, transactions, ids, metrics, null);
    }

    JooqLedgerService(DSLContext dsl, LedgerWriter writer, Clock clock, ConcurrencyRetryPolicy retryPolicy,
                      TransactionHelper transactions, IdGenerator ids, MeterRegistry metrics, MerchantId merchant) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.writer = Objects.requireNonNull(writer, "writer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.merchant = merchant;
    }

    /** The same engine, bound to one merchant: every account reference must belong to it. */
    public JooqLedgerService forMerchant(MerchantId merchant) {
        return new JooqLedgerService(dsl, writer, clock, retryPolicy, transactions, ids, metrics,
                Objects.requireNonNull(merchant, "merchant"));
    }

    @Override
    public Account createAccount(NewAccount req) {
        Objects.requireNonNull(req, "req");
        return inCallerTransactionOrNew(() -> createAccountOnce(req));
    }

    @Override
    public PostResult post(EntryRequest req) {
        Objects.requireNonNull(req, "req");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return postOnce(req);
        }
        return retryPolicy.retry(() -> transactions.inTransaction(() -> postOnce(req)));
    }

    @Override
    public PostResult reverse(EntryId id, String reason) {
        throw new UnsupportedOperationException("reverse lands with issue #24");
    }

    @Override
    public Balances balances(AccountId id) {
        throw new UnsupportedOperationException("balances lands with issue #24");
    }

    @Override
    public Balances balancesAsOf(AccountId id, Instant asOf) {
        throw new UnsupportedOperationException("balancesAsOf lands with issue #27");
    }

    @Override
    public TrialBalance trialBalance(Optional<Instant> asOf) {
        throw new UnsupportedOperationException("trialBalance lands with issue #24");
    }

    @Override
    public Page<JournalEntry> entries(EntryQuery q, Cursor c) {
        throw new UnsupportedOperationException("entries lands with issue #24");
    }

    @Override
    public IntegrityReport verifyIntegrity() {
        throw new UnsupportedOperationException("verifyIntegrity lands with issue #24");
    }

    private Account createAccountOnce(NewAccount req) {
        Account account = new Account(ids.accountId(), req.code(), req.type(), req.currency(), req.name(),
                req.overdraftLimitMinor(), req.metadata(), truncatedNow());
        try {
            dsl.insertInto(ACCOUNTS)
                    .set(ACCOUNTS.ID, account.id().value())
                    .set(ACCOUNTS.MERCHANT_ID, merchant == null ? null : merchant.value())
                    .set(ACCOUNTS.CODE, account.code())
                    .set(ACCOUNTS.TYPE, account.type().name())
                    .set(ACCOUNTS.CURRENCY, account.currency().name())
                    .set(ACCOUNTS.NAME, account.name())
                    .set(ACCOUNTS.OVERDRAFT_LIMIT_MINOR, account.overdraftLimitMinor())
                    .set(ACCOUNTS.METADATA, LedgerJson.toJsonb(account.metadata()))
                    .set(ACCOUNTS.CREATED_AT, LedgerWriter.offsetDateTime(account.createdAt()))
                    .execute();
            dsl.insertInto(ACCOUNT_BALANCES)
                    .set(ACCOUNT_BALANCES.ACCOUNT_ID, account.id().value())
                    .set(ACCOUNT_BALANCES.CURRENCY, account.currency().name())
                    .set(ACCOUNT_BALANCES.POSTED, 0L)
                    .set(ACCOUNT_BALANCES.PENDING_DELTA, 0L)
                    .set(ACCOUNT_BALANCES.ENCUMBERED, 0L)
                    .set(ACCOUNT_BALANCES.VERSION, 0L)
                    .set(ACCOUNT_BALANCES.LAST_EFFECTIVE_AT, LedgerWriter.offsetDateTime(Instant.EPOCH))
                    .execute();
        } catch (RuntimeException failure) {
            if (SqlStates.isUniqueViolation(failure)) {
                throw new IllegalArgumentException(
                        "account " + req.code() + " in " + req.currency() + " already exists", failure);
            }
            throw failure;
        }
        return account;
    }

    private PostResult postOnce(EntryRequest req) {
        List<AccountId> touched = touchedAccounts(req.postings());
        Map<AccountId, AccountState> states = loadStates(touched);
        Optional<PostResult.Rejected> rejection = EntryValidator.validate(req.postings(),
                account -> Optional.ofNullable(states.get(account)).map(AccountState::currency));
        if (rejection.isPresent()) {
            return rejection.get();
        }
        if (req.reverses().isPresent() && !validateReversalTarget(req.reverses().get())) {
            return rejected(RejectionCode.ALREADY_REVERSED,
                    "entry " + req.reverses().get() + " was already reversed");
        }

        Instant now = truncatedNow();
        Instant effectiveAt = nextEffectiveAt(now,
                touched.stream().map(account -> states.get(account).lastEffectiveAt).toList());
        List<AccountId> overdrawn = overdrawnAccounts(req.postings(), states);
        boolean forced = req.type().forced();
        if (!forced && !overdrawn.isEmpty()) {
            AccountState account = states.get(overdrawn.getFirst());
            return rejected(RejectionCode.INSUFFICIENT_FUNDS, "posting would take account " + overdrawn.getFirst()
                    + " (" + account.code() + ") below its overdraft limit of " + account.overdraftLimitMinor()
                    + " " + account.currency());
        }

        EntryId entryId = ids.entryId();
        List<Posting> postings = req.postings().stream()
                .map(request -> new Posting(entryId, request.account(), request.amountMinor(), request.currency(),
                        request.layer(), effectiveAt))
                .toList();
        JournalEntry entry = new JournalEntry(entryId, req.type(), req.description(), effectiveAt, now,
                req.reverses(), "", forced, req.metadata(), postings);
        if (!writer.append(entry, merchant)) {
            EntryId target = req.reverses().orElseThrow(() -> new IllegalStateException(
                    "the journal insert conflicted without a reversal"));
            return rejected(RejectionCode.ALREADY_REVERSED, "entry " + target + " was already reversed");
        }
        applyProjectionUpdates(touched, req.postings(), effectiveAt, states);
        afterCommit(() -> metrics.counter("ledgerline.postings.committed").increment(postings.size()));
        return new PostResult.Posted(entry, forced && !overdrawn.isEmpty());
    }

    /** True when the target exists and is not reversed yet; false only for the already-reversed case. */
    private boolean validateReversalTarget(EntryId target) {
        if (!writer.entryExists(target, merchant)) {
            throw new IllegalArgumentException("unknown entry: " + target);
        }
        return !writer.reversalExists(target, merchant);
    }

    /** The accounts of an entry, deduplicated and sorted, which is also the projection update order. */
    private static List<AccountId> touchedAccounts(List<PostingRequest> postings) {
        return postings.stream()
                .map(PostingRequest::account)
                .distinct()
                .sorted(Comparator.comparing(AccountId::value))
                .toList();
    }

    private Map<AccountId, AccountState> loadStates(List<AccountId> accounts) {
        List<String> ids = accounts.stream().map(AccountId::value).toList();
        var query = dsl.select(ACCOUNTS.ID, ACCOUNTS.CODE, ACCOUNTS.CURRENCY, ACCOUNTS.TYPE,
                        ACCOUNTS.OVERDRAFT_LIMIT_MINOR, ACCOUNT_BALANCES.POSTED, ACCOUNT_BALANCES.PENDING_DELTA,
                        ACCOUNT_BALANCES.ENCUMBERED, ACCOUNT_BALANCES.VERSION, ACCOUNT_BALANCES.LAST_EFFECTIVE_AT)
                .from(ACCOUNTS)
                .join(ACCOUNT_BALANCES).on(ACCOUNT_BALANCES.ACCOUNT_ID.eq(ACCOUNTS.ID))
                .where(ACCOUNTS.ID.in(ids));
        if (merchant != null) {
            query = query.and(ACCOUNTS.MERCHANT_ID.eq(merchant.value()));
        }
        Map<AccountId, AccountState> states = new LinkedHashMap<>();
        for (Record record : query.fetch()) {
            states.put(new AccountId(record.get(ACCOUNTS.ID)), new AccountState(
                    record.get(ACCOUNTS.CODE),
                    CurrencyCode.valueOf(record.get(ACCOUNTS.CURRENCY)),
                    AccountType.valueOf(record.get(ACCOUNTS.TYPE)),
                    record.get(ACCOUNTS.OVERDRAFT_LIMIT_MINOR),
                    record.get(ACCOUNT_BALANCES.POSTED),
                    record.get(ACCOUNT_BALANCES.PENDING_DELTA),
                    record.get(ACCOUNT_BALANCES.ENCUMBERED),
                    record.get(ACCOUNT_BALANCES.VERSION),
                    LedgerWriter.instant(record.get(ACCOUNT_BALANCES.LAST_EFFECTIVE_AT)).orElse(Instant.EPOCH)));
        }
        return states;
    }

    /** The instant of the new entry: {@code max(now, last effective_at of every touched account)}. */
    static Instant nextEffectiveAt(Instant now, List<Instant> lastEffectiveAts) {
        Instant candidate = now;
        for (Instant last : lastEffectiveAts) {
            if (last.isAfter(candidate)) {
                candidate = last;
            }
        }
        return candidate;
    }

    /** Signed per-layer sums of each touched account, keyed by layer ordinal: posted, pending, encumbered. */
    private static Map<AccountId, long[]> deltasByAccount(List<PostingRequest> postings) {
        Map<AccountId, long[]> deltas = new LinkedHashMap<>();
        for (PostingRequest posting : postings) {
            long[] delta = deltas.computeIfAbsent(posting.account(), account -> new long[3]);
            int layer = posting.layer().ordinal();
            delta[layer] = Math.addExact(delta[layer], posting.amountMinor());
        }
        return deltas;
    }

    private static List<AccountId> overdrawnAccounts(List<PostingRequest> postings,
                                                     Map<AccountId, AccountState> states) {
        Map<AccountId, long[]> deltas = deltasByAccount(postings);
        List<AccountId> overdrawn = new ArrayList<>();
        deltas.forEach((accountId, delta) -> {
            AccountState state = states.get(accountId);
            long postedAfter = Math.addExact(state.posted, delta[Layer.POSTED.ordinal()]);
            long encumberedAfter = Math.addExact(state.encumbered, delta[Layer.ENCUMBERED.ordinal()]);
            if (BalanceMath.presentedAvailable(state.type.normalSide(), postedAfter, encumberedAfter)
                    < -state.overdraftLimitMinor) {
                overdrawn.add(accountId);
            }
        });
        return overdrawn;
    }

    /**
     * The optimistic-concurrency update of FR-1.17. Ascending account order gives every writer the
     * same lock order, which is what keeps concurrent transfers from deadlocking on each other's
     * rows; the {@code version} predicate turns a lost race into a zero-row update instead of a
     * lost update.
     */
    private void applyProjectionUpdates(List<AccountId> touched, List<PostingRequest> postings, Instant effectiveAt,
                                        Map<AccountId, AccountState> states) {
        Map<AccountId, long[]> deltas = deltasByAccount(postings);
        for (AccountId accountId : touched) {
            long[] delta = deltas.get(accountId);
            AccountState state = states.get(accountId);
            int updated = dsl.update(ACCOUNT_BALANCES)
                    .set(ACCOUNT_BALANCES.POSTED, ACCOUNT_BALANCES.POSTED.plus(delta[Layer.POSTED.ordinal()]))
                    .set(ACCOUNT_BALANCES.PENDING_DELTA,
                            ACCOUNT_BALANCES.PENDING_DELTA.plus(delta[Layer.PENDING.ordinal()]))
                    .set(ACCOUNT_BALANCES.ENCUMBERED,
                            ACCOUNT_BALANCES.ENCUMBERED.plus(delta[Layer.ENCUMBERED.ordinal()]))
                    .set(ACCOUNT_BALANCES.VERSION, ACCOUNT_BALANCES.VERSION.plus(1L))
                    .set(ACCOUNT_BALANCES.LAST_EFFECTIVE_AT, DSL.greatest(ACCOUNT_BALANCES.LAST_EFFECTIVE_AT,
                            DSL.val(LedgerWriter.offsetDateTime(effectiveAt))))
                    .where(ACCOUNT_BALANCES.ACCOUNT_ID.eq(accountId.value()))
                    .and(ACCOUNT_BALANCES.VERSION.eq(state.version))
                    .execute();
            if (updated == 0) {
                throw new ConcurrencyConflictException("account " + accountId + " changed version since it was read "
                        + "(expected " + state.version + "); the transaction must be retried");
            }
        }
    }

    /** Runs a unit of work in the caller's transaction when there is one, otherwise in its own. */
    private <T> T inCallerTransactionOrNew(Supplier<T> work) {
        return TransactionSynchronizationManager.isActualTransactionActive()
                ? work.get()
                : transactions.inTransaction(work);
    }

    /** Counts the committed postings only once the surrounding transaction has actually committed. */
    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    /** Business time is stored at PostgreSQL's microsecond precision, never at nanoseconds. */
    private Instant truncatedNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static PostResult.Rejected rejected(RejectionCode code, String detail) {
        return new PostResult.Rejected(code, detail);
    }

    /** The account and projection values a write path reads once, before the versioned update. */
    private record AccountState(String code, CurrencyCode currency, AccountType type, long overdraftLimitMinor,
                                long posted, long pendingDelta, long encumbered, long version,
                                Instant lastEffectiveAt) {
    }
}
