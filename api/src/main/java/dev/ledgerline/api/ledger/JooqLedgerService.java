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
import dev.ledgerline.core.EntryType;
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
import dev.ledgerline.core.Totals;
import dev.ledgerline.core.TrialBalance;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SelectConditionStep;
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
 *   <li>every touched account's projection row is updated in ascending account-id order, and the
 *       {@link ConcurrencyStrategy} decides how a competing writer is noticed: a version check, a
 *       serializable transaction or a row lock. A write that loses raises
 *       {@link ConcurrencyConflictException};
 *   <li>the whole transaction is retried with {@link ConcurrencyRetryPolicy} when the engine owns
 *       the transaction, and the conflict is propagated to the owner when it does not;
 *   <li>{@code effective_at} is {@code max(clock.now(), last_effective_at of every touched
 *       account)} so each account's history stays monotone (FR-1.7).
 * </ul>
 *
 * <p>The Spring bean is the tenant-agnostic engine; {@link MerchantLedgers#forMerchant(MerchantId)}
 * returns a merchant-scoped view in which every account reference is checked against the merchant,
 * so another merchant's account is reported as {@code UNKNOWN_ACCOUNT} and never as a 403, which
 * would confirm that it exists.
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
    private final ConcurrencyStrategy strategy;
    private final ProjectionWriteSeam projectionWrites;
    private final MerchantId merchant;

    /** The tenant-agnostic engine bean; merchant-scoped instances come from {@link #forMerchant}. */
    @Autowired
    public JooqLedgerService(DSLContext dsl, LedgerWriter writer, Clock clock, ConcurrencyRetryPolicy retryPolicy,
                             TransactionHelper transactions, IdGenerator ids, MeterRegistry metrics,
                             ConcurrencyStrategy strategy) {
        this(dsl, writer, clock, retryPolicy, transactions, ids, metrics, strategy, ProjectionWriteSeam.NONE, null);
    }

    /**
     * The same engine with an explicit projection-write seam, for the race suite that must force two
     * writers to read one balance version before either writes it. Production uses
     * {@link ProjectionWriteSeam#NONE}.
     */
    JooqLedgerService(DSLContext dsl, LedgerWriter writer, Clock clock, ConcurrencyRetryPolicy retryPolicy,
                      TransactionHelper transactions, IdGenerator ids, MeterRegistry metrics,
                      ConcurrencyStrategy strategy, ProjectionWriteSeam projectionWrites, MerchantId merchant) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.writer = Objects.requireNonNull(writer, "writer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.strategy = Objects.requireNonNull(strategy, "strategy");
        this.projectionWrites = Objects.requireNonNull(projectionWrites, "projectionWrites");
        this.merchant = merchant;
    }

    /** The same engine, bound to one merchant: every account reference must belong to it. */
    public JooqLedgerService forMerchant(MerchantId merchant) {
        return new JooqLedgerService(dsl, writer, clock, retryPolicy, transactions, ids, metrics,
                strategy, projectionWrites, Objects.requireNonNull(merchant, "merchant"));
    }

    @Override
    public Account createAccount(NewAccount req) {
        Objects.requireNonNull(req, "req");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return createAccountOnce(req);
        }
        return retryPolicy.retry(() -> transactions.inTransaction(() -> createAccountOnce(req)));
    }

    @Override
    public PostResult post(EntryRequest req) {
        Objects.requireNonNull(req, "req");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return postOnce(req);
        }
        return retryPolicy.retry(() -> transactions.inTransaction(() -> postOnce(req)));
    }

    /**
     * Posts an entry that is not subject to the funds guard — a hold release or capture, where the
     * entry returns already-encumbered funds and the only legal path out of a hold must not be
     * rejectable. Same transaction and retry rules as {@link #post(EntryRequest)}.
     */
    public PostResult postWithoutFundsGuard(EntryRequest req) {
        Objects.requireNonNull(req, "req");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return store(req, false, "");
        }
        return retryPolicy.retry(() -> transactions.inTransaction(() -> store(req, false, "")));
    }

    @Override
    public PostResult reverse(EntryId id, String reason) {
        Objects.requireNonNull(id, "id");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return reverseOnce(id, reason);
        }
        return retryPolicy.retry(() -> transactions.inTransaction(() -> reverseOnce(id, reason)));
    }

    @Override
    public Balances balances(AccountId id) {
        Objects.requireNonNull(id, "id");
        AccountState state = requireState(id);
        return BalanceMath.present(state.type.normalSide(), state.posted, state.pendingDelta, state.encumbered,
                state.version, clock.instant());
    }

    @Override
    public Balances balancesAsOf(AccountId id, Instant asOf) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(asOf, "asOf");
        AccountState state = requireState(id);
        long[] sums = writer.sumsAsOf(id, asOf);
        return BalanceMath.present(state.type.normalSide(), sums[Layer.POSTED.ordinal()],
                sums[Layer.PENDING.ordinal()], sums[Layer.ENCUMBERED.ordinal()], state.version, asOf);
    }

    @Override
    public TrialBalance trialBalance(Optional<Instant> asOf) {
        Objects.requireNonNull(asOf, "asOf");
        Map<CurrencyCode, Map<Layer, long[]>> sums = writer.trialBalanceSums(asOf, merchant);
        Map<CurrencyCode, Map<Layer, Totals>> byCurrency = new LinkedHashMap<>();
        sums.forEach((currency, layers) -> {
            Map<Layer, Totals> totals = new EnumMap<>(Layer.class);
            layers.forEach((layer, pair) -> totals.put(layer, Totals.of(pair[0], pair[1])));
            byCurrency.put(currency, totals);
        });
        return new TrialBalance(byCurrency);
    }

    @Override
    public Page<JournalEntry> entries(EntryQuery q, Cursor c) {
        Objects.requireNonNull(q, "query");
        Objects.requireNonNull(c, "cursor");
        List<JournalEntry> fetched = writer.entriesPage(q, c, merchant);
        boolean hasMore = fetched.size() > q.limit();
        List<JournalEntry> page = hasMore ? List.copyOf(fetched.subList(0, q.limit())) : List.copyOf(fetched);
        return hasMore ? Page.of(page, Cursor.of(page.getLast().id().value())) : Page.last(page);
    }

    @Override
    public IntegrityReport verifyIntegrity() {
        Map<AccountId, AccountState> projections = loadStatesForMerchant();
        Map<AccountId, long[]> recomputed = writer.recomputedSums(merchant);
        List<IntegrityReport.ProjectionMismatch> mismatches = new ArrayList<>();
        Set<AccountId> accountIds = new LinkedHashSet<>(projections.keySet());
        accountIds.addAll(recomputed.keySet());
        for (AccountId accountId : accountIds) {
            AccountState projected = projections.get(accountId);
            long[] actual = recomputed.get(accountId);
            // An account without postings recomputes to zero, which a zero projection already
            // equals; only a missing projection row with non-zero sums is drift.
            long recomputedPosted = actual == null ? 0 : actual[Layer.POSTED.ordinal()];
            long recomputedPending = actual == null ? 0 : actual[Layer.PENDING.ordinal()];
            long recomputedEncumbered = actual == null ? 0 : actual[Layer.ENCUMBERED.ordinal()];
            if (projected != null
                    && projected.posted == recomputedPosted
                    && projected.pendingDelta == recomputedPending
                    && projected.encumbered == recomputedEncumbered) {
                continue;
            }
            CurrencyCode currency = projected != null ? projected.currency : CurrencyCode.CAD;
            mismatches.add(new IntegrityReport.ProjectionMismatch(accountId, currency,
                    projected == null ? 0 : projected.posted,
                    projected == null ? 0 : projected.pendingDelta,
                    projected == null ? 0 : projected.encumbered,
                    recomputedPosted, recomputedPending, recomputedEncumbered));
        }
        List<EntryId> unbalanced = writer.unbalancedEntries(merchant);
        int entriesChecked = Math.toIntExact(writer.countEntries(merchant));
        return mismatches.isEmpty() && unbalanced.isEmpty()
                ? IntegrityReport.ok(projections.size(), entriesChecked)
                : IntegrityReport.broken(projections.size(), entriesChecked, mismatches, unbalanced);
    }

    private PostResult reverseOnce(EntryId id, String reason) {
        JournalEntry target = writer.findEntry(id, merchant)
                .orElseThrow(() -> new IllegalArgumentException("unknown entry: " + id));
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("a reversal requires a reason (FR-1.3)");
        }
        if (writer.reversalExists(id, merchant)) {
            return rejected(RejectionCode.ALREADY_REVERSED, "entry " + id + " was already reversed");
        }
        List<PostingRequest> negated = target.postings().stream()
                .map(posting -> new PostingRequest(posting.accountId(), Math.negateExact(posting.amountMinor()),
                        posting.currency(), posting.layer()))
                .toList();
        EntryRequest request = new EntryRequest(EntryType.REVERSAL, "Reversal of " + id, negated, Optional.of(id),
                Map.of());
        // A reversal restores an earlier state and is therefore not subject to the funds guard:
        // otherwise the only legal correction path could itself be rejected.
        return store(request, false, reason);
    }

    private Account createAccountOnce(NewAccount req) {
        Account account = new Account(ids.accountId(), req.code(), req.type(), req.currency(), req.name(),
                req.overdraftLimitMinor(), req.metadata(), truncatedNow());
        // The duplicate is detected by the unique (merchant_id, code, currency) index through
        // ON CONFLICT DO NOTHING rather than by letting the insert fail: a failed statement aborts
        // the surrounding transaction, and this method may run inside the idempotency filter's
        // transaction, where a 400 answer still has to commit.
        int inserted = dsl.insertInto(ACCOUNTS)
                .set(ACCOUNTS.ID, account.id().value())
                .set(ACCOUNTS.MERCHANT_ID, merchant == null ? null : merchant.value())
                .set(ACCOUNTS.CODE, account.code())
                .set(ACCOUNTS.TYPE, account.type().name())
                .set(ACCOUNTS.CURRENCY, account.currency().name())
                .set(ACCOUNTS.NAME, account.name())
                .set(ACCOUNTS.OVERDRAFT_LIMIT_MINOR, account.overdraftLimitMinor())
                .set(ACCOUNTS.METADATA, LedgerJson.toJsonb(account.metadata()))
                .set(ACCOUNTS.CREATED_AT, LedgerWriter.offsetDateTime(account.createdAt()))
                .onConflict(ACCOUNTS.MERCHANT_ID, ACCOUNTS.CODE, ACCOUNTS.CURRENCY)
                .doNothing()
                .execute();
        if (inserted == 0) {
            throw new IllegalArgumentException(
                    "account " + req.code() + " in " + req.currency() + " already exists");
        }
        dsl.insertInto(ACCOUNT_BALANCES)
                .set(ACCOUNT_BALANCES.ACCOUNT_ID, account.id().value())
                .set(ACCOUNT_BALANCES.CURRENCY, account.currency().name())
                .set(ACCOUNT_BALANCES.POSTED, 0L)
                .set(ACCOUNT_BALANCES.PENDING_DELTA, 0L)
                .set(ACCOUNT_BALANCES.ENCUMBERED, 0L)
                .set(ACCOUNT_BALANCES.VERSION, 0L)
                .set(ACCOUNT_BALANCES.LAST_EFFECTIVE_AT, LedgerWriter.offsetDateTime(Instant.EPOCH))
                .execute();
        return account;
    }

    private PostResult postOnce(EntryRequest req) {
        return store(req, true, "");
    }

    /**
     * The one store path of the engine, shared by {@code post} and {@code reverse}: validate,
     * compute the effective instant, guard the available balance when {@code checkFunds} is on,
     * append through the writer, and bump every touched projection. A conflict that PostgreSQL
     * reports is raised as {@link ConcurrencyConflictException}, like a lost version check, so
     * callers handle one exception whichever strategy runs.
     */
    private PostResult store(EntryRequest req, boolean checkFunds, String reversalReason) {
        strategy.requireSuitableTransaction();
        try {
            return storeOnce(req, checkFunds, reversalReason);
        } catch (RuntimeException failure) {
            throw ConcurrencyRetryPolicy.asConflict(failure);
        }
    }

    private PostResult storeOnce(EntryRequest req, boolean checkFunds, String reversalReason) {
        List<AccountId> touched = touchedAccounts(req.postings());
        Map<AccountId, AccountState> states = strategy == ConcurrencyStrategy.PESSIMISTIC
                ? lockStates(touched)
                : loadStates(touched);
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
        if (checkFunds && !forced) {
            Optional<AccountId> breach = fundsGuardBreach(req.postings(), states);
            if (breach.isPresent()) {
                AccountId accountId = breach.get();
                AccountState account = states.get(accountId);
                return rejected(RejectionCode.INSUFFICIENT_FUNDS, "posting would take account " + accountId
                        + " (" + account.code() + ") below its overdraft limit of " + account.overdraftLimitMinor()
                        + " " + account.currency());
            }
        }

        // The deterministic interleaving point of the lost-update race test: every read is done,
        // nothing is written yet. Production binds ProjectionWriteSeam.NONE.
        projectionWrites.afterProjectionRead(touched);

        EntryId entryId = ids.entryId();
        List<Posting> postings = req.postings().stream()
                .map(request -> new Posting(entryId, request.account(), request.amountMinor(), request.currency(),
                        request.layer(), effectiveAt))
                .toList();
        JournalEntry entry = new JournalEntry(entryId, req.type(), req.description(), effectiveAt, now,
                req.reverses(), reversalReason, forced, req.metadata(), postings);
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
        return toStates(selectStates(accounts).fetch());
    }

    /**
     * Reads the same rows and locks them until the transaction ends. PostgreSQL sorts before it
     * locks, so every entry takes its locks in ascending account order, and two entries over the
     * same accounts can't each hold a row the other one needs. A transaction that waited gets the
     * values the previous owner committed.
     */
    private Map<AccountId, AccountState> lockStates(List<AccountId> accounts) {
        return toStates(selectStates(accounts).orderBy(ACCOUNTS.ID).forUpdate().of(ACCOUNT_BALANCES).fetch());
    }

    private SelectConditionStep<? extends Record> selectStates(List<AccountId> accounts) {
        return selectStates(ACCOUNTS.ID.in(accounts.stream().map(AccountId::value).toList()));
    }

    /** The accounts that match, limited to the merchant when the engine is bound to one. */
    private SelectConditionStep<? extends Record> selectStates(Condition condition) {
        return dsl.select(ACCOUNTS.ID, ACCOUNTS.CODE, ACCOUNTS.CURRENCY, ACCOUNTS.TYPE,
                        ACCOUNTS.OVERDRAFT_LIMIT_MINOR, ACCOUNT_BALANCES.POSTED, ACCOUNT_BALANCES.PENDING_DELTA,
                        ACCOUNT_BALANCES.ENCUMBERED, ACCOUNT_BALANCES.VERSION, ACCOUNT_BALANCES.LAST_EFFECTIVE_AT)
                .from(ACCOUNTS)
                .join(ACCOUNT_BALANCES).on(ACCOUNT_BALANCES.ACCOUNT_ID.eq(ACCOUNTS.ID))
                .where(condition)
                .and(merchant == null ? DSL.noCondition() : ACCOUNTS.MERCHANT_ID.eq(merchant.value()));
    }

    private static Map<AccountId, AccountState> toStates(Iterable<? extends Record> rows) {
        Map<AccountId, AccountState> states = new LinkedHashMap<>();
        for (Record record : rows) {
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

    /** One account and its projection; an account outside the merchant scope is unknown, not forbidden. */
    private AccountState requireState(AccountId id) {
        AccountState state = loadStates(List.of(id)).get(id);
        if (state == null) {
            throw new IllegalArgumentException("unknown account: " + id);
        }
        return state;
    }

    /** Every account of the merchant and its projection row, for the integrity recomputation. */
    private Map<AccountId, AccountState> loadStatesForMerchant() {
        return toStates(selectStates(DSL.noCondition()).fetch());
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
            if (BalanceMath.belowOverdraftLimit(state.type.normalSide(), postedAfter, encumberedAfter,
                    state.overdraftLimitMinor)) {
                overdrawn.add(accountId);
            }
        });
        return overdrawn;
    }

    /**
     * The first account, in posting order, that the funds guard rejects: the entry lowers its
     * available balance and leaves it below {@code -overdraft_limit_minor}. An already-negative
     * account accepts an entry that raises or does not change its available balance, which is what
     * lets a capture debit a receivable a dispute made negative.
     */
    private static Optional<AccountId> fundsGuardBreach(List<PostingRequest> postings,
                                                        Map<AccountId, AccountState> states) {
        Map<AccountId, long[]> deltas = deltasByAccount(postings);
        for (Map.Entry<AccountId, long[]> entry : deltas.entrySet()) {
            AccountState state = states.get(entry.getKey());
            long[] delta = entry.getValue();
            long postedAfter = Math.addExact(state.posted, delta[Layer.POSTED.ordinal()]);
            long encumberedAfter = Math.addExact(state.encumbered, delta[Layer.ENCUMBERED.ordinal()]);
            if (BalanceMath.breachesFundsGuard(state.type.normalSide(), state.posted, state.encumbered,
                    postedAfter, encumberedAfter, state.overdraftLimitMinor)) {
                return Optional.of(entry.getKey());
            }
        }
        return Optional.empty();
    }

    /**
     * The projection update of FR-1.17. Ascending account order gives every writer the same lock
     * order, which is what keeps concurrent transfers from deadlocking on each other's rows. Under
     * the optimistic strategy the {@code version} predicate turns a lost race into a zero-row
     * update. The other two leave it out, because PostgreSQL has already ruled the race out: the
     * row is locked, or its change cancels this transaction.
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
                    .and(strategy == ConcurrencyStrategy.OPTIMISTIC
                            ? ACCOUNT_BALANCES.VERSION.eq(state.version)
                            : DSL.noCondition())
                    .execute();
            if (updated == 0) {
                if (strategy != ConcurrencyStrategy.OPTIMISTIC) {
                    throw new IllegalStateException("account " + accountId + " has no balance row to update");
                }
                throw new ConcurrencyConflictException("account " + accountId + " changed version since it was read "
                        + "(expected " + state.version + "); the transaction must be retried");
            }
        }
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

    /** The account and projection values a write path reads once, before the update. */
    private record AccountState(String code, CurrencyCode currency, AccountType type, long overdraftLimitMinor,
                                long posted, long pendingDelta, long encumbered, long version,
                                Instant lastEffectiveAt) {
    }
}
