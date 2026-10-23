package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.AccountId;
import dev.ledgerline.core.Balances;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.EntryId;
import dev.ledgerline.core.EntryQuery;
import dev.ledgerline.core.JournalEntry;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.PostResult;
import dev.ledgerline.core.RejectionCode;
import dev.ledgerline.core.TrialBalance;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What one executed {@link LedgerOp} left behind: the ledger's result, the code the model expected
 * ({@code null} when the operation had to post) and, for operations expected to be rejected, the
 * observable state they must not have changed.
 */
public record StepResult(LedgerOp op, PostResult result, RejectionCode expectedCode, PreState preState) {

    public boolean isPosted() {
        return result instanceof PostResult.Posted;
    }

    public boolean isRejected() {
        return result instanceof PostResult.Rejected;
    }

    /**
     * The observable state of the ledger before an operation that was expected to be rejected: the
     * journal, the trial balance, the integrity verdict, every account's balances and the model's
     * reversal count. Comparing it after the step proves a rejected request changed nothing.
     */
    public record PreState(int entryCount, List<EntryId> entryIds, boolean integrityOk, TrialBalance trialBalance,
                           Map<AccountId, Balances> balances, int reversedCount) {

        static PreState capture(LedgerSession session) {
            LedgerService ledger = session.ledger();
            List<JournalEntry> entries = ledger.entries(EntryQuery.firstPage(EntryQuery.MAX_LIMIT), Cursor.NONE).items();
            Map<AccountId, Balances> balances = new LinkedHashMap<>();
            for (LedgerSession.ModelAccount account : session.accounts()) {
                balances.put(account.id(), ledger.balances(account.id()));
            }
            return new PreState(entries.size(), entries.stream().map(JournalEntry::id).toList(),
                    ledger.verifyIntegrity().ok(), ledger.trialBalance(Optional.empty()), balances,
                    session.reversedEntryCount());
        }

        void assertUnchanged(LedgerSession session, LedgerOp op) {
            LedgerService ledger = session.ledger();
            List<JournalEntry> entries = ledger.entries(EntryQuery.firstPage(EntryQuery.MAX_LIMIT), Cursor.NONE).items();
            List<EntryId> entryIdsNow = entries.stream().map(JournalEntry::id).toList();
            if (entryCount != entries.size() || !entryIds.equals(entryIdsNow)) {
                throw new AssertionError("a rejected " + op + " changed the journal: " + entryCount + " entries "
                        + entryIds + " became " + entries.size() + " entries " + entryIdsNow);
            }
            if (integrityOk != ledger.verifyIntegrity().ok()) {
                throw new AssertionError("a rejected " + op + " changed the integrity verdict");
            }
            TrialBalance trialBalanceNow = ledger.trialBalance(Optional.empty());
            if (!trialBalance.equals(trialBalanceNow)) {
                throw new AssertionError("a rejected " + op + " changed the trial balance: " + trialBalance
                        + " became " + trialBalanceNow);
            }
            for (Map.Entry<AccountId, Balances> before : balances.entrySet()) {
                Balances now = ledger.balances(before.getKey());
                if (!sameBalances(before.getValue(), now)) {
                    throw new AssertionError("a rejected " + op + " changed the balances of " + before.getKey()
                            + ": " + before.getValue() + " became " + now);
                }
            }
            if (reversedCount != session.reversedEntryCount()) {
                throw new AssertionError("a rejected " + op + " changed the reversal bookkeeping");
            }
        }

        /**
         * Balances are equal when the amounts and the projection version are equal; {@code asOf} is
         * the instant the read was observed at (the system clock in the Postgres tier), not account
         * state, so comparing it would fail on every rejected operation there.
         */
        private static boolean sameBalances(Balances before, Balances now) {
            return before.posted() == now.posted()
                    && before.pending() == now.pending()
                    && before.available() == now.available()
                    && before.version() == now.version();
        }
    }
}
