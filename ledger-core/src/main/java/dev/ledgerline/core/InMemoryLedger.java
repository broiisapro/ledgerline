package dev.ledgerline.core;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The in-memory reference ledger: a complete, single-threaded implementation of
 * {@link LedgerService} with the same rules the Postgres implementation enforces.
 *
 * <p>It keeps three things in lockstep: the immutable entries, the postings, and a mutable balance
 * projection per account in exactly the shape of the {@code account_balances} table
 * ({@code posted}, {@code pending_delta}, {@code encumbered}, {@code version},
 * {@code last_effective_at}). {@link #verifyIntegrity()} recomputes the projection from the
 * postings and reports any drift, which is what makes this model usable as the differential oracle
 * for the property suite (FR-1.25).
 *
 * <p>Behaviour that mirrors the database:
 * <ul>
 *   <li>entries are append-only; a correction is a new entry that reverses the old one (FR-1.3),
 *       and reversing the same entry twice is rejected with {@link RejectionCode#ALREADY_REVERSED};
 *   <li>effective time is {@code max(now, last_effective_at of every touched account)}, so each
 *       account's history is monotone (FR-1.7);
 *   <li>a posting that would take an account below {@code -overdraft_limit_minor} is rejected with
 *       {@link RejectionCode#INSUFFICIENT_FUNDS} unless the entry type is forced (FR-1.6); an entry
 *       that raises an already-negative account's available balance, or leaves it unchanged, is
 *       always accepted, because that is the way back above the limit.
 * </ul>
 *
 * <p>All methods are {@code synchronized}: the reference model serialises writes, and concurrency
 * control is the subject of the Postgres implementation (FR-1.17).
 */
public final class InMemoryLedger implements LedgerService {

    private final Clock clock;
    private final Supplier<AccountId> accountIds;
    private final Supplier<EntryId> entryIds;

    private final Map<AccountId, Account> accounts = new LinkedHashMap<>();
    private final Map<EntryId, JournalEntry> entries = new LinkedHashMap<>();
    private final Map<AccountId, Projection> projections = new LinkedHashMap<>();
    private final Set<EntryId> reversedEntries = new HashSet<>();

    /** A reference ledger whose ids come from the shared prefixed-UUIDv7 generator (decision K5). */
    public InMemoryLedger(Clock clock) {
        this(clock, () -> Ids.accountId(clock), () -> Ids.entryId(clock));
    }

    /**
     * A reference ledger with caller-supplied ids, for tests that need predictable identifiers.
     * The suppliers must produce valid {@link AccountId} and {@link EntryId} values.
     */
    public InMemoryLedger(Clock clock, Supplier<AccountId> accountIds, Supplier<EntryId> entryIds) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.accountIds = Objects.requireNonNull(accountIds, "accountIds");
        this.entryIds = Objects.requireNonNull(entryIds, "entryIds");
    }

    @Override
    public synchronized Account createAccount(NewAccount req) {
        Objects.requireNonNull(req, "req");
        boolean duplicate = accounts.values().stream()
                .anyMatch(account -> account.code().equals(req.code()) && account.currency() == req.currency());
        if (duplicate) {
            throw new IllegalArgumentException(
                    "account " + req.code() + " in " + req.currency() + " already exists");
        }
        Account account = new Account(accountIds.get(), req.code(), req.type(), req.currency(), req.name(),
                req.overdraftLimitMinor(), req.metadata(), clock.instant());
        accounts.put(account.id(), account);
        projections.put(account.id(), new Projection(account.currency()));
        return account;
    }

    @Override
    public synchronized PostResult post(EntryRequest req) {
        Objects.requireNonNull(req, "req");
        Optional<PostResult.Rejected> rejection = EntryValidator.validate(req.postings(), this::currencyOf);
        if (rejection.isPresent()) {
            return rejection.get();
        }
        if (req.reverses().isPresent()) {
            EntryId target = req.reverses().get();
            if (!entries.containsKey(target)) {
                throw new IllegalArgumentException("unknown entry: " + target);
            }
            if (reversedEntries.contains(target)) {
                return rejected(RejectionCode.ALREADY_REVERSED, "entry " + target + " was already reversed");
            }
        }
        PostResult result = store(req.type(), req.description(), req.postings(), req.reverses(), "",
                req.metadata(), true);
        if (result instanceof PostResult.Posted && req.reverses().isPresent()) {
            reversedEntries.add(req.reverses().get());
        }
        return result;
    }

    @Override
    public synchronized PostResult reverse(EntryId id, String reason) {
        Objects.requireNonNull(id, "id");
        JournalEntry entry = entries.get(id);
        if (entry == null) {
            throw new IllegalArgumentException("unknown entry: " + id);
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("a reversal requires a reason (FR-1.3)");
        }
        if (reversedEntries.contains(id)) {
            return rejected(RejectionCode.ALREADY_REVERSED, "entry " + id + " was already reversed");
        }
        List<PostingRequest> negated = entry.postings().stream()
                .map(posting -> new PostingRequest(posting.accountId(), Math.negateExact(posting.amountMinor()),
                        posting.currency(), posting.layer()))
                .toList();
        // A reversal restores an earlier state and is therefore not subject to the funds guard:
        // otherwise the only legal correction path could itself be rejected.
        PostResult result = store(EntryType.REVERSAL, "Reversal of " + id, negated, Optional.of(id), reason,
                Map.of(), false);
        if (result instanceof PostResult.Posted) {
            reversedEntries.add(id);
        }
        return result;
    }

    @Override
    public synchronized Balances balances(AccountId id) {
        Account account = requireAccount(id);
        Projection projection = projections.get(id);
        return BalanceMath.present(account.normalSide(), projection.posted, projection.pendingDelta,
                projection.encumbered, projection.version, clock.instant());
    }

    @Override
    public synchronized Balances balancesAsOf(AccountId id, Instant asOf) {
        Objects.requireNonNull(asOf, "asOf");
        Account account = requireAccount(id);
        Projection projection = projections.get(id);
        long[] sums = sumsAsOf(Optional.of(asOf), id);
        return BalanceMath.present(account.normalSide(), sums[0], sums[1], sums[2], projection.version, asOf);
    }

    @Override
    public synchronized TrialBalance trialBalance(Optional<Instant> asOf) {
        Objects.requireNonNull(asOf, "asOf");
        Map<CurrencyCode, Map<Layer, long[]>> sums = new LinkedHashMap<>();
        for (JournalEntry entry : entries.values()) {
            if (asOf.isPresent() && entry.effectiveAt().isAfter(asOf.get())) {
                continue;
            }
            for (Posting posting : entry.postings()) {
                long[] pair = sums
                        .computeIfAbsent(posting.currency(), currency -> new EnumMap<>(Layer.class))
                        .computeIfAbsent(posting.layer(), layer -> new long[2]);
                if (posting.amountMinor() > 0) {
                    pair[0] = Math.addExact(pair[0], posting.amountMinor());
                } else {
                    pair[1] = Math.addExact(pair[1], Math.negateExact(posting.amountMinor()));
                }
            }
        }
        Map<CurrencyCode, Map<Layer, Totals>> byCurrency = new LinkedHashMap<>();
        sums.forEach((currency, layers) -> {
            Map<Layer, Totals> totals = new EnumMap<>(Layer.class);
            layers.forEach((layer, pair) -> totals.put(layer, Totals.of(pair[0], pair[1])));
            byCurrency.put(currency, totals);
        });
        return new TrialBalance(byCurrency);
    }

    @Override
    public synchronized Page<JournalEntry> entries(EntryQuery query, Cursor cursor) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(cursor, "cursor");
        Comparator<JournalEntry> newestFirst = Comparator
                .comparing(JournalEntry::effectiveAt)
                .thenComparing(entry -> entry.id().value())
                .reversed();
        List<JournalEntry> matching = new ArrayList<>(entries.values().stream()
                .filter(entry -> matches(query, entry))
                .sorted(newestFirst)
                .toList());
        if (!cursor.isNone()) {
            JournalEntry cursorEntry = entries.get(new EntryId(cursor.value()));
            if (cursorEntry == null) {
                throw new IllegalArgumentException("unknown cursor: " + cursor.value());
            }
            matching.removeIf(entry -> newestFirst.compare(entry, cursorEntry) <= 0);
        }
        boolean hasMore = matching.size() > query.limit();
        List<JournalEntry> page = hasMore ? List.copyOf(matching.subList(0, query.limit())) : List.copyOf(matching);
        return hasMore ? Page.of(page, Cursor.of(page.getLast().id().value())) : Page.last(page);
    }

    @Override
    public synchronized IntegrityReport verifyIntegrity() {
        Map<AccountId, Projection> recomputed = new LinkedHashMap<>();
        for (JournalEntry entry : entries.values()) {
            for (Posting posting : entry.postings()) {
                Projection projection = recomputed.computeIfAbsent(posting.accountId(),
                        accountId -> new Projection(posting.currency()));
                addToProjection(projection, posting.layer(), posting.amountMinor());
            }
        }
        List<IntegrityReport.ProjectionMismatch> mismatches = new ArrayList<>();
        Set<AccountId> accountIds = new LinkedHashSet<>(projections.keySet());
        accountIds.addAll(recomputed.keySet());
        for (AccountId accountId : accountIds) {
            Projection projected = projections.get(accountId);
            Projection actual = recomputed.get(accountId);
            // An account without postings recomputes to zero, which a zero projection already
            // equals; only a missing projection row with non-zero sums is drift.
            long recomputedPosted = actual == null ? 0 : actual.posted;
            long recomputedPending = actual == null ? 0 : actual.pendingDelta;
            long recomputedEncumbered = actual == null ? 0 : actual.encumbered;
            CurrencyCode currency = actual != null ? actual.currency
                    : projected != null ? projected.currency : CurrencyCode.CAD;
            if (projected == null
                    || projected.posted != recomputedPosted
                    || projected.pendingDelta != recomputedPending
                    || projected.encumbered != recomputedEncumbered) {
                mismatches.add(new IntegrityReport.ProjectionMismatch(accountId, currency,
                        projected == null ? 0 : projected.posted,
                        projected == null ? 0 : projected.pendingDelta,
                        projected == null ? 0 : projected.encumbered,
                        recomputedPosted, recomputedPending, recomputedEncumbered));
            }
        }
        List<EntryId> unbalanced = entries.values().stream()
                .filter(entry -> !entry.balanced())
                .map(JournalEntry::id)
                .toList();
        return mismatches.isEmpty() && unbalanced.isEmpty()
                ? IntegrityReport.ok(projections.size(), entries.size())
                : IntegrityReport.broken(projections.size(), entries.size(), mismatches, unbalanced);
    }

    private PostResult store(EntryType type, String description, List<PostingRequest> requests,
                             Optional<EntryId> reverses, String reversalReason, Map<String, String> metadata,
                             boolean checkFunds) {
        Instant effectiveAt = nextEffectiveAt(requests);
        boolean forced = type.forced();
        Map<AccountId, Deltas> deltas = deltasByRequests(requests);
        List<AccountId> overdrawn = belowLimitAccounts(deltas);
        if (checkFunds && !forced) {
            Optional<AccountId> breach = fundsGuardBreach(deltas);
            if (breach.isPresent()) {
                Account account = accounts.get(breach.get());
                return rejected(RejectionCode.INSUFFICIENT_FUNDS,
                        "posting would take account " + account.id() + " (" + account.code() + ") below its overdraft limit of "
                                + account.overdraftLimitMinor() + " " + account.currency());
            }
        }
        EntryId id = entryIds.get();
        List<Posting> postings = requests.stream()
                .map(request -> new Posting(id, request.account(), request.amountMinor(), request.currency(),
                        request.layer(), effectiveAt))
                .toList();
        JournalEntry entry = new JournalEntry(id, type, description, effectiveAt, clock.instant(), reverses,
                reversalReason, forced, metadata, postings);
        entries.put(id, entry);
        Map<AccountId, Deltas> applied = deltasByAccount(postings);
        applied.forEach((accountId, accountDeltas) -> {
            Projection projection = projections.get(accountId);
            addToProjection(projection, Layer.POSTED, accountDeltas.posted);
            addToProjection(projection, Layer.PENDING, accountDeltas.pending);
            addToProjection(projection, Layer.ENCUMBERED, accountDeltas.encumbered);
            projection.version++;
            if (effectiveAt.isAfter(projection.lastEffectiveAt)) {
                projection.lastEffectiveAt = effectiveAt;
            }
        });
        return new PostResult.Posted(entry, forced && !overdrawn.isEmpty());
    }

    /** The instant of the new entry: {@code max(now, last effective_at of every touched account)}. */
    private Instant nextEffectiveAt(List<PostingRequest> requests) {
        Instant candidate = clock.instant();
        for (PostingRequest request : requests) {
            Instant last = projections.get(request.account()).lastEffectiveAt;
            if (last.isAfter(candidate)) {
                candidate = last;
            }
        }
        return candidate;
    }

    /**
     * Every touched account whose available balance ends below its floor, in posting order. This is
     * the FR-1.6 "forced entry overdraws" flag, not the rejection rule: an already-negative account
     * may stay negative through a non-forced entry that does not lower it, so only the after-state
     * matters here.
     */
    private List<AccountId> belowLimitAccounts(Map<AccountId, Deltas> deltas) {
        List<AccountId> below = new ArrayList<>();
        deltas.forEach((accountId, delta) -> {
            Account account = accounts.get(accountId);
            Projection projection = projections.get(accountId);
            long postedAfter = Math.addExact(projection.posted, delta.posted);
            long encumberedAfter = Math.addExact(projection.encumbered, delta.encumbered);
            if (BalanceMath.belowOverdraftLimit(account.normalSide(), postedAfter, encumberedAfter,
                    account.overdraftLimitMinor())) {
                below.add(accountId);
            }
        });
        return below;
    }

    /**
     * The first account, in posting order, that the funds guard rejects: the entry lowers its
     * available balance and leaves it below {@code -overdraft_limit_minor}.
     */
    private Optional<AccountId> fundsGuardBreach(Map<AccountId, Deltas> deltas) {
        for (Map.Entry<AccountId, Deltas> entry : deltas.entrySet()) {
            Account account = accounts.get(entry.getKey());
            Projection projection = projections.get(entry.getKey());
            Deltas delta = entry.getValue();
            long postedAfter = Math.addExact(projection.posted, delta.posted);
            long encumberedAfter = Math.addExact(projection.encumbered, delta.encumbered);
            if (BalanceMath.breachesFundsGuard(account.normalSide(), projection.posted, projection.encumbered,
                    postedAfter, encumberedAfter, account.overdraftLimitMinor())) {
                return Optional.of(entry.getKey());
            }
        }
        return Optional.empty();
    }

    private static Map<AccountId, Deltas> deltasByRequests(List<PostingRequest> requests) {
        Map<AccountId, Deltas> deltas = new LinkedHashMap<>();
        for (PostingRequest request : requests) {
            deltas.computeIfAbsent(request.account(), accountId -> new Deltas())
                    .add(request.layer(), request.amountMinor());
        }
        return deltas;
    }

    private Map<AccountId, Deltas> deltasByAccount(List<Posting> postings) {
        Map<AccountId, Deltas> deltas = new LinkedHashMap<>();
        for (Posting posting : postings) {
            deltas.computeIfAbsent(posting.accountId(), accountId -> new Deltas())
                    .add(posting.layer(), posting.amountMinor());
        }
        return deltas;
    }

    /** Signed per-layer sums of one account, filtered by effective time: [posted, pending, encumbered]. */
    private long[] sumsAsOf(Optional<Instant> asOf, AccountId accountId) {
        long[] sums = new long[3];
        for (JournalEntry entry : entries.values()) {
            if (asOf.isPresent() && entry.effectiveAt().isAfter(asOf.get())) {
                continue;
            }
            for (Posting posting : entry.postings()) {
                if (!posting.accountId().equals(accountId)) {
                    continue;
                }
                sums[posting.layer().ordinal()] = Math.addExact(sums[posting.layer().ordinal()], posting.amountMinor());
            }
        }
        return sums;
    }

    private boolean matches(EntryQuery query, JournalEntry entry) {
        if (query.type().isPresent() && entry.type() != query.type().get()) {
            return false;
        }
        if (query.currency().isPresent()
                && entry.postings().stream().noneMatch(posting -> posting.currency() == query.currency().get())) {
            return false;
        }
        if (query.account().isPresent()
                && entry.postings().stream().noneMatch(posting -> posting.accountId().equals(query.account().get()))) {
            return false;
        }
        if (query.fromEffectiveAt().isPresent() && entry.effectiveAt().isBefore(query.fromEffectiveAt().get())) {
            return false;
        }
        if (query.toEffectiveAt().isPresent() && entry.effectiveAt().isAfter(query.toEffectiveAt().get())) {
            return false;
        }
        return query.search().isEmpty() || entry.id().value().contains(query.search().get());
    }

    private Account requireAccount(AccountId id) {
        Objects.requireNonNull(id, "id");
        Account account = accounts.get(id);
        if (account == null) {
            throw new IllegalArgumentException("unknown account: " + id);
        }
        return account;
    }

    private Optional<CurrencyCode> currencyOf(AccountId accountId) {
        Account account = accounts.get(accountId);
        return account == null ? Optional.empty() : Optional.of(account.currency());
    }

    private static void addToProjection(Projection projection, Layer layer, long amount) {
        switch (layer) {
            case POSTED -> projection.posted = Math.addExact(projection.posted, amount);
            case PENDING -> projection.pendingDelta = Math.addExact(projection.pendingDelta, amount);
            case ENCUMBERED -> projection.encumbered = Math.addExact(projection.encumbered, amount);
        }
    }

    private static PostResult.Rejected rejected(RejectionCode code, String detail) {
        return new PostResult.Rejected(code, detail);
    }

    /** The mutable projection row, in the shape of {@code account_balances}. */
    private static final class Projection {
        private final CurrencyCode currency;
        private long posted;
        private long pendingDelta;
        private long encumbered;
        private long version;
        private Instant lastEffectiveAt = Instant.EPOCH;

        private Projection(CurrencyCode currency) {
            this.currency = currency;
        }
    }

    /** Per-layer deltas of one account for one entry. */
    private static final class Deltas {
        private long posted;
        private long pending;
        private long encumbered;

        private void add(Layer layer, long amount) {
            switch (layer) {
                case POSTED -> posted = Math.addExact(posted, amount);
                case PENDING -> pending = Math.addExact(pending, amount);
                case ENCUMBERED -> encumbered = Math.addExact(encumbered, amount);
            }
        }
    }
}
