package dev.ledgerline.core;

import java.time.Instant;
import java.util.Optional;

/**
 * The ledger port (PRD section 9). Signatures are frozen for Phase 1: adding a method here needs
 * orchestrator approval through a contract PR.
 *
 * <p>The in-memory implementation in this module is the reference model; the Postgres
 * implementation lives in the api module and must agree with it row for row.
 *
 * <p>All business time comes from the implementation's injected {@link java.time.Clock}.
 */
public interface LedgerService {

    Account createAccount(NewAccount req);

    /**
     * Posts one entry. Must be called inside the caller's transaction (api implementation) or
     * standalone (in-memory reference model).
     */
    PostResult post(EntryRequest req);

    /** Posts the reversal of an existing entry; reversing twice is rejected. */
    PostResult reverse(EntryId id, String reason);

    /** Current balances of an account and the projection version they were read at. */
    Balances balances(AccountId id);

    /** Balances computed from postings with {@code effective_at <= asOf} (inclusive, FR-1.7). */
    Balances balancesAsOf(AccountId id, Instant asOf);

    /** Totals per currency and layer, optionally as of an instant. */
    TrialBalance trialBalance(Optional<Instant> asOf);

    /** One page of journal entries, newest first. */
    Page<JournalEntry> entries(EntryQuery q, Cursor c);

    /** Checks that the balance projection equals the sums recomputed from the postings. */
    IntegrityReport verifyIntegrity();
}
