package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** FR-1.4: the three balance definitions and their normal-side presentation. */
class BalanceMathTest {

    private static final Instant AS_OF = Instant.parse("2026-10-17T00:00:00Z");

    @Test
    void aDebitNormalAccountPresentsSignedSumsAsTheyAre() {
        Balances balances = BalanceMath.present(NormalSide.DEBIT, 5_000, 1_000, 2_000, 7, AS_OF);

        assertEquals(5_000, balances.posted());
        assertEquals(6_000, balances.pending(), "pending = posted + pending layer");
        assertEquals(3_000, balances.available(), "available = posted - |encumbered|");
        assertEquals(7, balances.version());
        assertEquals(AS_OF, balances.asOf());
    }

    @Test
    void aCreditNormalAccountPresentsTheSameSumsTheOtherWayRound() {
        // 50.00 owed to the merchant: a credit of 5 000 minor units is stored as -5 000.
        Balances balances = BalanceMath.present(NormalSide.CREDIT, -5_000, -1_000, 2_000, 3, AS_OF);

        assertEquals(5_000, balances.posted());
        assertEquals(6_000, balances.pending());
        assertEquals(3_000, balances.available(),
                "a hold arrives as a debit on a credit-normal account and must still reduce availability");
    }

    @Test
    void anEncumbranceAlwaysReducesAvailability() {
        assertEquals(3_000, BalanceMath.presentedAvailable(NormalSide.DEBIT, 5_000, 2_000));
        assertEquals(3_000, BalanceMath.presentedAvailable(NormalSide.DEBIT, 5_000, -2_000));
        assertEquals(3_000, BalanceMath.presentedAvailable(NormalSide.CREDIT, -5_000, 2_000));
        assertEquals(3_000, BalanceMath.presentedAvailable(NormalSide.CREDIT, -5_000, -2_000));
    }

    @Test
    void pendingNeverCountsEncumbrances() {
        assertEquals(6_000, BalanceMath.presentedPending(NormalSide.DEBIT, 5_000, 1_000));
        assertEquals(6_000, BalanceMath.presentedPending(NormalSide.CREDIT, -5_000, -1_000));
    }

    @Test
    void theFundsGuardComparesTheAvailableBalanceBeforeAndAfter() {
        // an account already below its floor: only an entry that lowers it is a breach,
        // otherwise nothing could bring the account back up
        assertFalse(BalanceMath.breachesFundsGuard(NormalSide.DEBIT, -1_500, 0, -1_000, 0, 0),
                "raising an already-negative balance is accepted");
        assertFalse(BalanceMath.breachesFundsGuard(NormalSide.DEBIT, -1_500, 0, -1_500, 0, 0),
                "leaving an already-negative balance unchanged is accepted");
        assertTrue(BalanceMath.breachesFundsGuard(NormalSide.DEBIT, -1_500, 0, -1_600, 0, 0),
                "lowering it further is the breach");
        // the same rule in credit-normal presentation
        assertFalse(BalanceMath.breachesFundsGuard(NormalSide.CREDIT, 1_500, 0, 1_000, 0, 0));
        assertTrue(BalanceMath.breachesFundsGuard(NormalSide.CREDIT, 1_500, 0, 1_600, 0, 0));
        // an account at or above its floor still fails on the after-state, as FR-1.6 says
        assertTrue(BalanceMath.breachesFundsGuard(NormalSide.DEBIT, 500, 0, -1, 0, 0));
        assertFalse(BalanceMath.breachesFundsGuard(NormalSide.DEBIT, 500, 0, 0, 0, 0));
        // the overdraft limit moves the floor for both halves of the comparison
        assertFalse(BalanceMath.breachesFundsGuard(NormalSide.DEBIT, -1_400, 0, -1_500, 0, 1_500));
        assertTrue(BalanceMath.breachesFundsGuard(NormalSide.DEBIT, -1_500, 0, -1_501, 0, 1_500));
    }

    @Test
    void belowOverdraftLimitUsesThePresentationAndTheFloor() {
        assertTrue(BalanceMath.belowOverdraftLimit(NormalSide.DEBIT, -1, 0, 0));
        assertFalse(BalanceMath.belowOverdraftLimit(NormalSide.DEBIT, -1, 0, 1));
        assertTrue(BalanceMath.belowOverdraftLimit(NormalSide.CREDIT, 1, 0, 0));
        assertFalse(BalanceMath.belowOverdraftLimit(NormalSide.CREDIT, 1, 0, 1));
    }

    @Test
    void overflowIsLoudRatherThanSilent() {
        assertThrows(ArithmeticException.class,
                () -> BalanceMath.presentedPending(NormalSide.DEBIT, Long.MAX_VALUE, 1));
        assertThrows(ArithmeticException.class,
                () -> BalanceMath.presentedAvailable(NormalSide.DEBIT, Long.MIN_VALUE, -1));
    }
}
