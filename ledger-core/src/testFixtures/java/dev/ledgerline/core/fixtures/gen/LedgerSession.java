package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.BalanceMath;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.NormalSide;
import dev.ledgerline.core.Posting;
import dev.ledgerline.core.PostingRequest;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.RejectionCode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.LongConsumer;

/**
 * One property-test scenario running against a {@link LedgerService}: it executes generated
 * {@link LedgerOp}s, keeps the model the predictions and invariants are checked against (per
 * account: the POSTED, PENDING and ENCUMBERED sums recomputed from the postings the ledger
 * accepted), and counts the operations a run has performed.
 *
 * <p>When the {@link LedgerUnderTest} exposes a reference implementation, every operation is run
 * against both sides: the outcomes must be identical, and the invariant checker compares the two
 * implementations' balances, trial balances and entries after every step (the FR-1.25 differential
 * check the Postgres tier uses). Accounts and entries are referenced by their index in creation
 * order, because each implementation mints its own ids.
 *
 * <p>The model is deliberately independent of the ledger's own projections: the invariant checker
 * compares the ledger's balances with these recomputed sums after every step, so a bug in the
 * projection cannot hide behind a matching bug in the prediction.
 *
 * <p>The session also predicts the exact outcome of every operation. For deliberately faulty ops
 * the command declares the code; for normal ops the session derives it: an already-reversed target
 * gives {@link RejectionCode#ALREADY_REVERSED}, an entry that would take a touched account below
 * its overdraft limit gives {@link RejectionCode#INSUFFICIENT_FUNDS} (unless the entry type is
 * forced), and anything else must post.
 */
public final class LedgerSession {

    /** The shape-valid id of the deliberately unknown account; never minted by a test ledger. */
    static final String UNKNOWN_ACCOUNT_ID = "acct_zzzzzzzzzzzzzzzzzzzzzzzzzz";

    private final LedgerService ledger;
    private final LedgerService reference;
    private final LongConsumer operations;
    private final List<ModelAccount> accounts = new ArrayList<>();
    private final Map<AccountId, ModelAccount> accountsById = new LinkedHashMap<>();
    private final Map<AccountId, Integer> referenceAccountIndexes = new LinkedHashMap<>();
    private final List<ModelEntry> entries = new ArrayList<>();
    private final Map<EntryId, Integer> entryIndexes = new LinkedHashMap<>();
    private final List<EntryId> referenceEntryIds = new ArrayList<>();
    private final Map<EntryId, Integer> referenceEntryIndexes = new LinkedHashMap<>();
    private final Set<Integer> reversedEntryIndexes = new LinkedHashSet<>();
    private final Set<AccountId> forcedOverdrawn = new LinkedHashSet<>();
    private int accountCodes;

    public LedgerSession(LedgerUnderTest underTest, LongConsumer operations) {
        Objects.requireNonNull(underTest, "underTest");
        this.ledger = underTest.ledger();
        this.reference = underTest.reference().orElse(null);
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    public LedgerService ledger() {
        return ledger;
    }

    /** The differential reference, when the under-test exposes one. */
    public Optional<LedgerService> reference() {
        return Optional.ofNullable(reference);
    }

    /** Executes one operation and checks every invariant that must hold after the step. */
    public StepResult executeAndCheck(LedgerOp op) {
        StepResult step = execute(Objects.requireNonNull(op, "op"));
        Invariants.checkAfterStep(this, step);
        return step;
    }

    private StepResult execute(LedgerOp op) {
        return switch (op) {
            case LedgerOp.CreateAccount create -> createAccount(create);
            case LedgerOp.Post post -> post(post);
            case LedgerOp.Reverse reverse -> reverse(reverse);
        };
    }

    private StepResult createAccount(LedgerOp.CreateAccount op) {
        NewAccount request = new NewAccount("coa_" + (++accountCodes), op.type(), op.currency(),
                "property coa_" + accountCodes, op.overdraftLimitMinor(), Map.of());
        Account account = ledger.createAccount(request);
        operations.accept(1);
        Account referenceAccount = reference == null ? null : reference.createAccount(request);
        ModelAccount model = new ModelAccount(accounts.size(), account,
                referenceAccount == null ? null : referenceAccount.id());
        accounts.add(model);
        accountsById.put(account.id(), model);
        if (referenceAccount != null) {
            referenceAccountIndexes.put(referenceAccount.id(), model.index());
        }
        return new StepResult(op, null, null, null);
    }

    private StepResult post(LedgerOp.Post op) {
        RejectionCode expected = expectedRejection(op);
        StepResult.PreState before = expected == null ? null : StepResult.PreState.capture(this);
        operations.accept(1);
        PostResult result = ledger.post(request(op, false));
        JournalEntry referenceEntry = runOnReference(() -> reference.post(request(op, true)), result, op);
        if (result instanceof PostResult.Posted posted) {
            record(posted.entry(), referenceEntry);
        }
        return new StepResult(op, result, expected, before);
    }

    private StepResult reverse(LedgerOp.Reverse op) {
        ModelEntry target = entries.get(op.entryIndex());
        RejectionCode expected = reversedEntryIndexes.contains(op.entryIndex())
                ? RejectionCode.ALREADY_REVERSED
                : null;
        StepResult.PreState before = expected == null ? null : StepResult.PreState.capture(this);
        operations.accept(1);
        PostResult result = ledger.reverse(target.id(), op.reason());
        JournalEntry referenceEntry = runOnReference(
                () -> reference.reverse(referenceEntryIds.get(op.entryIndex()), op.reason()), result, op);
        if (result instanceof PostResult.Posted posted) {
            record(posted.entry(), referenceEntry);
        }
        return new StepResult(op, result, expected, before);
    }

    /**
     * Runs the same operation against the reference, when there is one, asserting both sides
     * observed the same outcome. Returns the reference's stored entry for a posted op.
     */
    private JournalEntry runOnReference(Callable<PostResult> referenceCall,
                                        PostResult primaryResult, LedgerOp op) {
        if (reference == null) {
            return null;
        }
        PostResult referenceResult;
        try {
            referenceResult = referenceCall.call();
        } catch (Exception failure) {
            throw new AssertionError("the reference rejected " + op + " with an exception: " + failure, failure);
        }
        assertSameOutcome(primaryResult, referenceResult, op);
        return referenceResult instanceof PostResult.Posted posted ? posted.entry() : null;
    }

    private static void assertSameOutcome(PostResult primary, PostResult reference, LedgerOp op) {
        if (primary instanceof PostResult.Posted primaryPosted
                && reference instanceof PostResult.Posted referencePosted) {
            if (primaryPosted.overdrawnByForcedEntry() != referencePosted.overdrawnByForcedEntry()) {
                throw new AssertionError("the two implementations disagree on overdrawnByForcedEntry for " + op);
            }
            return;
        }
        if (primary instanceof PostResult.Rejected primaryRejected
                && reference instanceof PostResult.Rejected referenceRejected) {
            if (primaryRejected.code() != referenceRejected.code()) {
                throw new AssertionError("the two implementations rejected " + op + " differently: "
                        + primaryRejected.code() + " vs " + referenceRejected.code());
            }
            return;
        }
        throw new AssertionError("the two implementations disagree on the outcome of " + op + ": "
                + primary + " vs " + reference);
    }

    private EntryRequest request(LedgerOp.Post op, boolean referenceSide) {
        List<PostingRequest> postings = op.postings().stream()
                .map(posting -> new PostingRequest(accountId(posting.accountIndex(), referenceSide),
                        posting.amountMinor(), posting.currency(), posting.layer()))
                .toList();
        Optional<EntryId> reverses = op.reversesEntryIndex() == LedgerOp.NO_REVERSAL
                ? Optional.empty()
                : Optional.of(entryId(op.reversesEntryIndex(), referenceSide));
        return new EntryRequest(op.type(), op.description(), postings, reverses, Map.of());
    }

    private AccountId accountId(int accountIndex, boolean referenceSide) {
        if (accountIndex == LedgerOp.UNKNOWN_ACCOUNT) {
            return AccountId.of(UNKNOWN_ACCOUNT_ID);
        }
        return referenceSide ? accounts.get(accountIndex).referenceId() : accounts.get(accountIndex).id();
    }

    private EntryId entryId(int entryIndex, boolean referenceSide) {
        return referenceSide ? referenceEntryIds.get(entryIndex) : entries.get(entryIndex).id();
    }

    /** The model index of a stored account; used to normalise entries for the differential check. */
    int accountIndex(AccountId id, boolean referenceSide) {
        Integer index = referenceSide ? referenceAccountIndexes.get(id) : primaryAccountIndex(id);
        if (index == null) {
            throw new AssertionError("unknown account " + id + " on the "
                    + (referenceSide ? "reference" : "primary") + " side");
        }
        return index;
    }

    /** The model index of a stored entry; used to compare reversal links for the differential check. */
    Integer entryIndex(EntryId id, boolean referenceSide) {
        return referenceSide ? referenceEntryIndexes.get(id) : entryIndexes.get(id);
    }

    EntryId referenceEntryId(int entryIndex) {
        return referenceEntryIds.get(entryIndex);
    }

    private Integer primaryAccountIndex(AccountId id) {
        ModelAccount account = accountsById.get(id);
        return account == null ? null : account.index();
    }

    /** The outcome the model predicts for a post whose command did not declare one. */
    private RejectionCode expectedRejection(LedgerOp.Post op) {
        if (op.expectedRejection() != null) {
            return op.expectedRejection();
        }
        if (op.reversesEntryIndex() != LedgerOp.NO_REVERSAL
                && reversedEntryIndexes.contains(op.reversesEntryIndex())) {
            return RejectionCode.ALREADY_REVERSED;
        }
        return fundsShortfall(op.type(), op.postings()) ? RejectionCode.INSUFFICIENT_FUNDS : null;
    }

    /**
     * True when the entry breaches the funds guard, the rule the ledger applies in flight (FR-1.6,
     * decision K37): a touched account ends below its overdraft limit <em>and</em> the entry lowered
     * its available balance. An entry that raises an already-negative balance, or leaves it
     * unchanged, is accepted. Forced entry types skip the guard.
     */
    private boolean fundsShortfall(EntryType type, List<LedgerOp.Posting> postings) {
        if (type.forced()) {
            return false;
        }
        for (Map.Entry<ModelAccount, long[]> entry : deltasByAccount(postings).entrySet()) {
            ModelAccount account = entry.getKey();
            long[] delta = entry.getValue();
            long postedAfter = Math.addExact(account.postedMinor(), delta[Layer.POSTED.ordinal()]);
            long encumberedAfter = Math.addExact(account.encumberedMinor(), delta[Layer.ENCUMBERED.ordinal()]);
            if (BalanceMath.breachesFundsGuard(account.normalSide(), account.postedMinor(),
                    account.encumberedMinor(), postedAfter, encumberedAfter, account.overdraftLimitMinor())) {
                return true;
            }
        }
        return false;
    }

    /** True when the entry leaves a touched account below its floor, whatever direction it moved it. */
    private boolean endsBelowLimit(List<LedgerOp.Posting> postings) {
        for (Map.Entry<ModelAccount, long[]> entry : deltasByAccount(postings).entrySet()) {
            ModelAccount account = entry.getKey();
            long[] delta = entry.getValue();
            long postedAfter = Math.addExact(account.postedMinor(), delta[Layer.POSTED.ordinal()]);
            long encumberedAfter = Math.addExact(account.encumberedMinor(), delta[Layer.ENCUMBERED.ordinal()]);
            if (BalanceMath.belowOverdraftLimit(account.normalSide(), postedAfter, encumberedAfter,
                    account.overdraftLimitMinor())) {
                return true;
            }
        }
        return false;
    }

    /** The signed per-layer deltas of every known account in the postings, in posting order. */
    private Map<ModelAccount, long[]> deltasByAccount(List<LedgerOp.Posting> postings) {
        Map<ModelAccount, long[]> deltas = new LinkedHashMap<>();
        for (LedgerOp.Posting posting : postings) {
            if (posting.accountIndex() == LedgerOp.UNKNOWN_ACCOUNT) {
                continue;
            }
            ModelAccount account = accounts.get(posting.accountIndex());
            long[] delta = deltas.computeIfAbsent(account, key -> new long[Layer.values().length]);
            delta[posting.layer().ordinal()] = Math.addExact(delta[posting.layer().ordinal()], posting.amountMinor());
        }
        return deltas;
    }

    /** Records a posted entry in the model: projections, entry list and the reversal link. */
    private void record(JournalEntry entry, JournalEntry referenceEntry) {
        ModelEntry model = new ModelEntry(entries.size(), entry.id(), entry.type(), entry.forced(), entry.postings());
        entries.add(model);
        entryIndexes.put(entry.id(), model.index());
        if (referenceEntry != null) {
            referenceEntryIds.add(referenceEntry.id());
            referenceEntryIndexes.put(referenceEntry.id(), model.index());
        }
        for (Posting posting : entry.postings()) {
            accountsById.get(posting.accountId()).apply(posting.layer(), posting.amountMinor());
        }
        entry.reverses().ifPresent(target -> reversedEntryIndexes.add(entryIndexes.get(target)));
    }

    /** Refreshes the forced-overdrawn bookkeeping after a step (FR-1.6). */
    void updateForcedOverdrawn(StepResult step) {
        if (step.result() instanceof PostResult.Posted posted && posted.entry().forced()) {
            for (Posting posting : posted.entry().postings()) {
                ModelAccount account = accountsById.get(posting.accountId());
                if (presentedAvailable(account) < -account.overdraftLimitMinor()) {
                    forcedOverdrawn.add(account.id());
                }
            }
        }
        forcedOverdrawn.removeIf(id -> presentedAvailable(accountsById.get(id))
                >= -accountsById.get(id).overdraftLimitMinor());
    }

    boolean isForcedOverdrawn(ModelAccount account) {
        return forcedOverdrawn.contains(account.id());
    }

    long presentedAvailable(ModelAccount account) {
        return BalanceMath.presentedAvailable(account.normalSide(), account.postedMinor(), account.encumberedMinor());
    }

    int reversedEntryCount() {
        return reversedEntryIndexes.size();
    }

    ModelAccount accountById(AccountId id) {
        return accountsById.get(id);
    }

    public List<ModelAccount> accounts() {
        return List.copyOf(accounts);
    }

    public ModelAccount account(int index) {
        return accounts.get(index);
    }

    public int lastAccountIndex() {
        return accounts.size() - 1;
    }

    public int entryCount() {
        return entries.size();
    }

    public ModelEntry entry(int index) {
        return entries.get(index);
    }

    public List<Integer> accountIndexes(CurrencyCode currency) {
        List<Integer> indexes = new ArrayList<>();
        for (ModelAccount account : accounts) {
            if (account.currency() == currency) {
                indexes.add(account.index());
            }
        }
        return indexes;
    }

    public List<Integer> reversedEntryIndexes() {
        return List.copyOf(reversedEntryIndexes);
    }

    public List<Integer> holdEntryIndexes() {
        List<Integer> holds = new ArrayList<>();
        for (ModelEntry entry : entries) {
            if (entry.type() == EntryType.HOLD) {
                holds.add(entry.index());
            }
        }
        return holds;
    }

    /** The negated postings of an entry, as a plan for a reversal (by {@code reverse} or by post). */
    public List<LedgerOp.Posting> negatedPostings(int entryIndex) {
        return entries.get(entryIndex).postings().stream()
                .map(posting -> new LedgerOp.Posting(accountsById.get(posting.accountId()).index(),
                        Math.negateExact(posting.amountMinor()), posting.currency(), posting.layer()))
                .toList();
    }

    /**
     * True when reversing the entry would not take any touched account below its overdraft limit.
     * {@link LedgerService#reverse} deliberately skips the funds guard (a correction must always be
     * possible), so the generator only chooses entries whose reversal honours the limit; the
     * property suite then keeps the FR-1.25 invariant literal. A repeated reversal is always safe:
     * it is rejected with {@link RejectionCode#ALREADY_REVERSED} and changes nothing.
     */
    public boolean correctionIsSafe(int entryIndex) {
        return !endsBelowLimit(negatedPostings(entryIndex));
    }

    /** A reference account as the model sees it: immutable identity plus the recomputed projections. */
    public static final class ModelAccount {

        private final int index;
        private final Account account;
        private final AccountId referenceId;
        private long postedMinor;
        private long pendingDeltaMinor;
        private long encumberedMinor;

        private ModelAccount(int index, Account account, AccountId referenceId) {
            this.index = index;
            this.account = account;
            this.referenceId = referenceId;
        }

        void apply(Layer layer, long amount) {
            switch (layer) {
                case POSTED -> postedMinor = Math.addExact(postedMinor, amount);
                case PENDING -> pendingDeltaMinor = Math.addExact(pendingDeltaMinor, amount);
                case ENCUMBERED -> encumberedMinor = Math.addExact(encumberedMinor, amount);
            }
        }

        public int index() {
            return index;
        }

        public AccountId id() {
            return account.id();
        }

        /** The id the reference implementation minted for this account; null without a reference. */
        public AccountId referenceId() {
            return referenceId;
        }

        public Account account() {
            return account;
        }

        public CurrencyCode currency() {
            return account.currency();
        }

        public NormalSide normalSide() {
            return account.normalSide();
        }

        public long overdraftLimitMinor() {
            return account.overdraftLimitMinor();
        }

        public long postedMinor() {
            return postedMinor;
        }

        public long pendingDeltaMinor() {
            return pendingDeltaMinor;
        }

        public long encumberedMinor() {
            return encumberedMinor;
        }
    }

    /** A stored entry as the model sees it. */
    public record ModelEntry(int index, EntryId id, EntryType type, boolean forced, List<Posting> postings) {

        public ModelEntry {
            postings = List.copyOf(postings);
        }
    }
}
