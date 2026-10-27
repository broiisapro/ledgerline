package dev.ledgerline.api.ledger;

import dev.ledgerline.core.AccountId;
import java.util.List;

/**
 * The seam between the projection read and the version-conditional projection write of
 * {@link JooqLedgerService}. Production binds {@link #NONE}, which does nothing at all: this is not
 * a feature, it is the deterministic interleaving point the lost-update race test needs (decision
 * K54).
 *
 * <p>The test suite binds an implementation that holds the first writers that touch one account
 * until a second writer has also read that account's projection, so two transactions provably read
 * the same {@code account_balances.version} before either writes it. Without such a seam a race
 * test can only hope the scheduler produces that interleaving, and a classic-bug test that detects
 * its bug only sometimes does not meet PRD section 12.
 *
 * <p>The hook is called once per entry, after every read the write path performs and before the
 * entry is appended, so a paused writer holds no lock, has written nothing and can be released in
 * any order.
 */
@FunctionalInterface
public interface ProjectionWriteSeam {

    /** The production seam: it does nothing and adds no branch to the write path. */
    ProjectionWriteSeam NONE = accounts -> {
    };

    /**
     * Called by the engine once per posted entry, after the touched projections were read and before
     * anything is written, with the accounts the entry touches in ascending account-id order.
     */
    void afterProjectionRead(List<AccountId> accounts);
}
