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
import java.util.function.LongConsumer;

/**
 * One property-test scenario running against a {@link LedgerService}: it executes generated
 * {@link LedgerOp}s, keeps the model the predictions and invariants are checked against (per
 * account: the POSTED, PENDING and ENCUMBERED sums recomputed from the postings the ledger
 * accepted), and counts the operations a run has performed.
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
    private final LongConsumer operations;
    private final List<ModelAccount> accounts = new ArrayList<>();
    private final Map<AccountId, ModelAccount> accountsById = new LinkedHashMap<>();
    private final List<ModelEntry> entries = new ArrayList<>();
    private final Map<EntryId, Integer> entryIndexes = new LinkedHashMap<>();
    private final Set<Integer> reversedEntryIndexes = new LinkedHashSet<>();
    private final Set<AccountId> forcedOverdrawn = new LinkedHashSet<>();
    private int accountCodes;

    public LedgerSession(LedgerService ledger, LongConsumer operations) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    public LedgerService ledger() {
        return ledger;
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
        String code = "coa_" + (++accountCodes);
        Account account = ledger.createAccount(new NewAccount(code, op.type(), op.currency(), "property " + code,
                op.overdraftLimitMinor(), Map.of()));
        operations.accept(1);
        ModelAccount model = new ModelAccount(accounts.size(), account);
        accounts.add(model);
        accountsById.put(account.id(), model);
        return new StepResult(op, null, null, null);
    }

    private StepResult post(LedgerOp.Post op) {
        RejectionCode expected = expectedRejection(op);
        StepResult.PreState before = expected == null ? null : StepResult.PreState.capture(this);
        operations.accept(1);
        PostResult result = ledger.post(request(op));
        if (result instanceof PostResult.Posted posted) {
            record(posted.entry());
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
        if (result instanceof PostResult.Posted posted) {
            record(posted.entry());
        }
        return new StepResult(op, result, expected, before);
    }

    private EntryRequest request(LedgerOp.Post op) {
        List<PostingRequest> postings = op.postings().stream()
                .map(posting -> new PostingRequest(accountId(posting.accountIndex()), posting.amountMinor(),
                        posting.currency(), posting.layer()))
                .toList();
        Optional<EntryId> reverses = op.reversesEntryIndex() == LedgerOp.NO_REVERSAL
                ? Optional.empty()
                : Optional.of(entries.get(op.reversesEntryIndex()).id());
        return new EntryRequest(op.type(), op.description(), postings, reverses, Map.of());
    }

    private AccountId accountId(int accountIndex) {
        if (accountIndex == LedgerOp.UNKNOWN_ACCOUNT) {
            return AccountId.of(UNKNOWN_ACCOUNT_ID);
        }
        return accounts.get(accountIndex).id();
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
     * True when the entry would take a touched account below its overdraft limit, the rule the
     * ledger applies in flight (FR-1.6). Forced entry types skip the guard.
     */
    private boolean fundsShortfall(EntryType type, List<LedgerOp.Posting> postings) {
        if (type.forced()) {
            return false;
        }
        Map<ModelAccount, long[]> deltas = new LinkedHashMap<>();
        for (LedgerOp.Posting posting : postings) {
            if (posting.accountIndex() == LedgerOp.UNKNOWN_ACCOUNT) {
                continue;
            }
            ModelAccount account = accounts.get(posting.accountIndex());
            long[] delta = deltas.computeIfAbsent(account, key -> new long[Layer.values().length]);
            delta[posting.layer().ordinal()] = Math.addExact(delta[posting.layer().ordinal()], posting.amountMinor());
        }
        for (Map.Entry<ModelAccount, long[]> entry : deltas.entrySet()) {
            ModelAccount account = entry.getKey();
            long[] delta = entry.getValue();
            long postedAfter = Math.addExact(account.postedMinor(), delta[Layer.POSTED.ordinal()]);
            long encumberedAfter = Math.addExact(account.encumberedMinor(), delta[Layer.ENCUMBERED.ordinal()]);
            if (BalanceMath.presentedAvailable(account.normalSide(), postedAfter, encumberedAfter)
                    < -account.overdraftLimitMinor()) {
                return true;
            }
        }
        return false;
    }

    /** Records a posted entry in the model: projections, entry list and the reversal link. */
    private void record(JournalEntry entry) {
        ModelEntry model = new ModelEntry(entries.size(), entry.id(), entry.type(), entry.forced(), entry.postings());
        entries.add(model);
        entryIndexes.put(entry.id(), model.index());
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
        return !fundsShortfall(EntryType.REVERSAL, negatedPostings(entryIndex));
    }

    /** A reference account as the model sees it: immutable identity plus the recomputed projections. */
    public static final class ModelAccount {

        private final int index;
        private final Account account;
        private long postedMinor;
        private long pendingDeltaMinor;
        private long encumberedMinor;

        private ModelAccount(int index, Account account) {
            this.index = index;
            this.account = account;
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
