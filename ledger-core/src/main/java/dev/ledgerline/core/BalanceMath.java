package dev.ledgerline.core;

import java.time.Instant;

/**
 * The three balance definitions of FR-1.4, applied in the account's normal-side presentation:
 *
 * <pre>
 *   posted    = sum of POSTED-layer amounts
 *   pending   = sum of POSTED and PENDING-layer amounts
 *   available = posted - |sum of ENCUMBERED-layer amounts|
 * </pre>
 *
 * <p>The absolute value is what makes an encumbrance always reduce availability, whichever
 * direction it was posted in: for a credit-normal merchant balance a hold arrives as a debit, so
 * its presented amount is negative and {@code |encumbered|} still subtracts. Arithmetic is exact
 * ({@link Math#addExact} and friends) so a value that would overflow fails loudly.
 */
public final class BalanceMath {

    private BalanceMath() {
    }

    /** {@code posted + pendingDelta} in normal-side presentation. */
    public static long presentedPending(NormalSide side, long postedMinor, long pendingDeltaMinor) {
        return Math.addExact(side.present(postedMinor), side.present(pendingDeltaMinor));
    }

    /** {@code posted - |encumbered|} in normal-side presentation. */
    public static long presentedAvailable(NormalSide side, long postedMinor, long encumberedMinor) {
        return Math.subtractExact(side.present(postedMinor), Math.absExact(side.present(encumberedMinor)));
    }

    /** True when the presentation is below the account's floor, {@code -overdraft_limit_minor}. */
    public static boolean belowOverdraftLimit(NormalSide side, long postedMinor, long encumberedMinor,
                                              long overdraftLimitMinor) {
        return presentedAvailable(side, postedMinor, encumberedMinor) < -overdraftLimitMinor;
    }

    /**
     * FR-1.6's funds guard as corrected by decision K37: an entry breaches it only when it
     * <strong>lowers</strong> an account's available balance and leaves that balance below
     * {@code -overdraft_limit_minor}. The comparison is what makes an already-negative account
     * usable again: a capture that debits a receivable a dispute has driven negative does not lower
     * anything, so the legal path back is never rejected. An entry that lowers the balance while it
     * is still at or above the floor is accepted or rejected by the after-state alone, exactly as
     * before.
     */
    public static boolean breachesFundsGuard(NormalSide side, long postedBeforeMinor, long encumberedBeforeMinor,
                                             long postedAfterMinor, long encumberedAfterMinor,
                                             long overdraftLimitMinor) {
        long before = presentedAvailable(side, postedBeforeMinor, encumberedBeforeMinor);
        long after = presentedAvailable(side, postedAfterMinor, encumberedAfterMinor);
        return after < before && after < -overdraftLimitMinor;
    }

    /**
     * The three balances of an account in normal-side presentation (FR-1.4). This is the only place
     * a balance is turned into presentation form.
     */
    public static Balances present(NormalSide side, long postedMinor, long pendingDeltaMinor, long encumberedMinor,
                                   long version, Instant asOf) {
        return new Balances(
                side.present(postedMinor),
                presentedPending(side, postedMinor, pendingDeltaMinor),
                presentedAvailable(side, postedMinor, encumberedMinor),
                version,
                asOf);
    }
}
