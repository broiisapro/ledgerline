package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    void overflowIsLoudRatherThanSilent() {
        assertThrows(ArithmeticException.class,
                () -> BalanceMath.presentedPending(NormalSide.DEBIT, Long.MAX_VALUE, 1));
        assertThrows(ArithmeticException.class,
                () -> BalanceMath.presentedAvailable(NormalSide.DEBIT, Long.MIN_VALUE, -1));
    }
}
