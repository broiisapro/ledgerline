package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.FeeCalculator.Split;
import org.junit.jupiter.api.Test;

/**
 * FR-1.12: {@code fee = round_half_even(gross * bps / 10_000) + fixed} and
 * {@code net = gross - fee}. Only the percentage part is rounded, and the net is never rounded
 * independently, so no minor unit can appear or disappear.
 */
class FeeSplitTest {

    @Test
    void defaultMerchantPricingOnTheSmokePayment() {
        // 100.00 CAD at 290 bps + 30 minor units: the number the smoke script prints.
        Split split = FeeCalculator.split(10_000, 290, 30);
        assertEquals(320, split.feeMinor());
        assertEquals(9_680, split.netMinor());
        assertEquals(10_000, split.grossMinor());
    }

    @Test
    void percentageIsRoundedHalfEven() {
        assertEquals(1, FeeCalculator.feeMinor(10_500, 1, 0)); // 1.05 -> 1
        assertEquals(2, FeeCalculator.feeMinor(15_000, 1, 0)); // 1.5  -> 2 (upper neighbour is even)
        assertEquals(2, FeeCalculator.feeMinor(25_000, 1, 0)); // 2.5  -> 2 (lower neighbour is even)
        assertEquals(4, FeeCalculator.feeMinor(35_000, 1, 0)); // 3.5  -> 4 (upper neighbour is even)
        assertEquals(0, FeeCalculator.feeMinor(4_999, 1, 0)); // 0.4999 -> 0
    }

    @Test
    void jpyFeesUseTheSameMinorUnitsWithoutAnExponent() {
        // 5 000 JPY at 290 bps + 30 yen.
        Split split = FeeCalculator.split(5_000, 290, 30);
        assertEquals(175, split.feeMinor());
        assertEquals(4_825, split.netMinor());
        assertEquals(0, CurrencyCode.JPY.minorUnitExponent());
    }

    @Test
    void netIsAlwaysGrossMinusFee() {
        long[][] examples = {
                {10_000, 290, 30},
                {1, 0, 1},
                {999, 290, 30},
                {123_456_789, 275, 15},
                {5_000, 0, 0},
        };
        for (long[] example : examples) {
            Split split = FeeCalculator.split(example[0], example[1], example[2]);
            assertEquals(example[0], split.grossMinor(),
                    () -> "fee + net must equal the gross for " + java.util.Arrays.toString(example));
            assertEquals(Math.subtractExact(example[0], split.feeMinor()), split.netMinor());
        }
    }

    @Test
    void zeroPercentageLeavesOnlyTheFixedFee() {
        assertEquals(30, FeeCalculator.feeMinor(10_000, 0, 30));
        assertEquals(0, FeeCalculator.feeMinor(10_000, 0, 0));
    }

    @Test
    void theFormulaIsNotClamped() {
        // The building block computes the formula it is given; refusing a fee above the gross is the
        // payments layer's decision, not a rounding rule.
        Split split = FeeCalculator.split(100, 10_000, 100);
        assertEquals(200, split.feeMinor());
        assertEquals(-100, split.netMinor());
    }

    @Test
    void nonsensicalInputIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> FeeCalculator.feeMinor(-1, 290, 30));
        assertThrows(IllegalArgumentException.class, () -> FeeCalculator.feeMinor(100, -1, 30));
        assertThrows(IllegalArgumentException.class, () -> FeeCalculator.feeMinor(100, 290, -1));
        assertTrue(FeeCalculator.BPS_DENOMINATOR == 10_000);
    }
}
