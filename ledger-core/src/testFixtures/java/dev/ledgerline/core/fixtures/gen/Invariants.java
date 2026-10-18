package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.Balances;
import dev.ledgerline.core.BalanceMath;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryQuery;
import dev.ledgerline.core.EntryValidator;
import dev.ledgerline.core.IntegrityReport;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.NormalSide;
import dev.ledgerline.core.Posting;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.RejectionCode;
import dev.ledgerline.core.TrialBalance;
import java.util.List;
import java.util.Optional;

/**
 * The invariants FR-1.25 checks after <em>every</em> step, deliberately recomputed from the raw
 * postings rather than trusting the implementation:
 *
 * <ol>
 *   <li>the outcome is exactly the one the model predicted ({@link RejectionCode#UNBALANCED},
 *       {@code CURRENCY_MISMATCH}, {@code ZERO_AMOUNT}, {@code UNKNOWN_ACCOUNT},
 *       {@code INSUFFICIENT_FUNDS} or {@code ALREADY_REVERSED} for faults and repeats, a post
 *       otherwise), and a rejected request changed nothing;
 *   <li>every stored entry balances per currency and layer and carries 2 to 100 non-zero postings;
 *   <li>the trial balance nets to zero;
 *   <li>every account's balances equal the sums recomputed from the postings, and no account sits
 *       below its overdraft limit outside an entry a forced type drove there;
 *   <li>{@code verifyIntegrity()} still holds;
 *   <li>the forced-entry flag on {@link PostResult.Posted} matches whether the forced entry pushed
 *       a touched account below its limit.
 * </ol>
 *
 * <p>A violation is thrown as an {@link AssertionError} so jetCheck treats it as a falsified
 * property and shrinks the command sequence to the smallest failing one.
 */
final class Invariants {

    private Invariants() {
    }

    static void checkAfterStep(LedgerSession session, StepResult step) {
        assertOutcome(session, step);
        session.updateForcedOverdrawn(step);
        assertJournalIntegrity(session);
        assertTrialBalance(session);
        assertAccountBalances(session);
        assertNoOverdraftOutsideForcedEntries(session);
        assertVerifyIntegrity(session);
        assertForcedFlag(session, step);
    }

    private static void assertOutcome(LedgerSession session, StepResult step) {
        if (step.op() instanceof LedgerOp.CreateAccount) {
            if (step.result() != null) {
                throw new AssertionError("a created account produced a post result: " + step.result());
            }
            return;
        }
        if (step.result() instanceof PostResult.Rejected rejected) {
            RejectionCode expected = step.expectedCode();
            if (expected == null) {
                throw new AssertionError("the ledger rejected an operation that had to be accepted: "
                        + rejected.code() + " (" + rejected.detail() + ") on " + step.op());
            }
            if (rejected.code() != expected) {
                throw new AssertionError("expected " + expected + " but got " + rejected.code() + " ("
                        + rejected.detail() + ") on " + step.op());
            }
            step.preState().assertUnchanged(session, step.op());
            return;
        }
        if (step.expectedCode() != null) {
            throw new AssertionError("expected " + step.expectedCode() + " but the entry was posted: " + step.op());
        }
    }

    private static void assertJournalIntegrity(LedgerSession session) {
        List<JournalEntry> entries = session.ledger()
                .entries(EntryQuery.firstPage(EntryQuery.MAX_LIMIT), Cursor.NONE)
                .items();
        if (entries.size() != session.entryCount()) {
            throw new AssertionError("the ledger stores " + entries.size() + " entries but the model recorded "
                    + session.entryCount());
        }
        for (JournalEntry entry : entries) {
            if (!entry.balanced()) {
                throw new AssertionError("stored entry " + entry.id() + " does not balance per currency and layer: "
                        + entry.postings());
            }
            if (entry.postings().size() < EntryValidator.MIN_POSTINGS
                    || entry.postings().size() > EntryValidator.MAX_POSTINGS) {
                throw new AssertionError("stored entry " + entry.id() + " has " + entry.postings().size()
                        + " postings, outside " + EntryValidator.MIN_POSTINGS + ".." + EntryValidator.MAX_POSTINGS);
            }
            for (Posting posting : entry.postings()) {
                if (posting.amountMinor() == 0) {
                    throw new AssertionError("stored entry " + entry.id() + " has a zero posting: " + posting);
                }
            }
        }
    }

    private static void assertTrialBalance(LedgerSession session) {
        TrialBalance trialBalance = session.ledger().trialBalance(Optional.empty());
        if (!trialBalance.balanced()) {
            throw new AssertionError("the trial balance does not net to zero: " + trialBalance.byCurrency());
        }
    }

    private static void assertAccountBalances(LedgerSession session) {
        for (LedgerSession.ModelAccount account : session.accounts()) {
            Balances balances = session.ledger().balances(account.id());
            NormalSide side = account.normalSide();
            long posted = side.present(account.postedMinor());
            long pending = BalanceMath.presentedPending(side, account.postedMinor(), account.pendingDeltaMinor());
            long available = BalanceMath.presentedAvailable(side, account.postedMinor(), account.encumberedMinor());
            if (balances.posted() != posted || balances.pending() != pending || balances.available() != available) {
                throw new AssertionError("account " + account.id() + " reports " + balances
                        + " but the postings recompute to posted=" + posted + " pending=" + pending
                        + " available=" + available);
            }
        }
    }

    private static void assertNoOverdraftOutsideForcedEntries(LedgerSession session) {
        for (LedgerSession.ModelAccount account : session.accounts()) {
            long available = session.presentedAvailable(account);
            if (available < -account.overdraftLimitMinor() && !session.isForcedOverdrawn(account)) {
                throw new AssertionError("account " + account.id() + " available " + available
                        + " is below its overdraft limit " + account.overdraftLimitMinor()
                        + " without a forced entry having driven it there");
            }
        }
    }

    private static void assertVerifyIntegrity(LedgerSession session) {
        IntegrityReport report = session.ledger().verifyIntegrity();
        List<IntegrityReport.ProjectionMismatch> realDrift = report.projectionMismatches().stream()
                .filter(Invariants::isRealDrift)
                .toList();
        if (!realDrift.isEmpty() || !report.unbalancedEntries().isEmpty()) {
            throw new AssertionError("verifyIntegrity found drift: mismatches=" + realDrift
                    + " unbalanced=" + report.unbalancedEntries());
        }
    }

    /**
     * The in-memory ledger reports a projection mismatch for an account with no postings at all:
     * its projection and its recomputation are both all-zero, so there is nothing that differs. The
     * false positive is filtered here; a mismatch with any non-zero side is real drift. Reported to
     * the ledger engine as a foundation finding.
     */
    private static boolean isRealDrift(IntegrityReport.ProjectionMismatch mismatch) {
        return mismatch.projectedPosted() != 0
                || mismatch.projectedPending() != 0
                || mismatch.projectedEncumbered() != 0
                || mismatch.recomputedPosted() != 0
                || mismatch.recomputedPending() != 0
                || mismatch.recomputedEncumbered() != 0;
    }

    private static void assertForcedFlag(LedgerSession session, StepResult step) {
        if (!(step.result() instanceof PostResult.Posted posted)) {
            return;
        }
        boolean anyTouchedBelow = false;
        for (Posting posting : posted.entry().postings()) {
            LedgerSession.ModelAccount account = session.accountById(posting.accountId());
            if (session.presentedAvailable(account) < -account.overdraftLimitMinor()) {
                anyTouchedBelow = true;
            }
        }
        boolean expected = posted.entry().forced() && anyTouchedBelow;
        if (posted.overdrawnByForcedEntry() != expected) {
            throw new AssertionError("overdrawnByForcedEntry=" + posted.overdrawnByForcedEntry()
                    + " on " + posted.entry().id() + " but the forced flag is " + posted.entry().forced()
                    + " and a touched account is below its limit: " + anyTouchedBelow);
        }
    }
}
