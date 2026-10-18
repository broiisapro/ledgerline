package dev.ledgerline.core.property;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.FeeCalculator;
import dev.ledgerline.core.FeeCalculator.Split;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import org.jetbrains.jetCheck.Generator;
import org.jetbrains.jetCheck.PropertyChecker;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The fee-split arithmetic properties (FR-1.12): for random gross amounts, fee rates in basis
 * points and fixed fees, {@code net + fee == gross} must hold, and the fee must be exactly
 * {@code round_half_even(gross * bps / 10_000) + fixed} — one rounding, never two. A version that
 * rounds the fee and the net independently drifts by a minor unit at ties and the property fails.
 *
 * <p>Fees are minor-unit integers in every currency, JPY included: no exponent ever enters the
 * split, which is why the generated case carries the currency and the property asserts the
 * currency-free identity for all of them.
 */
@Tag("property")
class FeeSplitPropertyTest {

    private record FeeCase(long grossMinor, long feeBps, long fixedFeeMinor, CurrencyCode currency) {
    }

    @Test
    void netPlusFeeEqualsGross() {
        PropertyChecker.forAll(feeCases(), FeeSplitPropertyTest::assertSplitIsExact);
    }

    @Test
    void feeRoundsHalfEvenAtExactlyOnePlace() {
        assertEquals(0, FeeCalculator.feeMinor(1, 5_000, 0), "0.5 rounds to zero");
        assertEquals(2, FeeCalculator.feeMinor(3, 5_000, 0), "1.5 rounds to two");
        assertEquals(2, FeeCalculator.feeMinor(5, 5_000, 0), "2.5 rounds to two");
        assertEquals(4, FeeCalculator.feeMinor(7, 5_000, 0), "3.5 rounds to four");
        assertEquals(3, FeeCalculator.feeMinor(3, 5_000, 1), "1.5 rounds to two, then the fixed fee is added");
        assertEquals(0, FeeCalculator.feeMinor(0, 10_000, 0), "the boundary: zero gross, maximum rate");
        assertEquals(10_000, FeeCalculator.feeMinor(10_000, 10_000, 0), "the boundary: maximum rate");
    }

    private static boolean assertSplitIsExact(FeeCase feeCase) {
        Split split = FeeCalculator.split(feeCase.grossMinor(), feeCase.feeBps(), feeCase.fixedFeeMinor());
        long expectedFee = Math.addExact(expectedPercentageFee(feeCase), feeCase.fixedFeeMinor());

        assertEquals(expectedFee, split.feeMinor(), () -> "half-even fee for " + feeCase);
        assertEquals(Math.subtractExact(feeCase.grossMinor(), expectedFee), split.netMinor(),
                () -> "net is gross minus the fee for " + feeCase);
        assertEquals(feeCase.grossMinor(), split.grossMinor(), () -> "net + fee for " + feeCase);
        return true;
    }

    /** The single HALF_EVEN rounding of {@code gross * bps / 10_000}, computed independently here. */
    private static long expectedPercentageFee(FeeCase feeCase) {
        return BigDecimal.valueOf(feeCase.grossMinor())
                .multiply(BigDecimal.valueOf(feeCase.feeBps()))
                .divide(BigDecimal.valueOf(FeeCalculator.BPS_DENOMINATOR), 0, RoundingMode.HALF_EVEN)
                .longValueExact();
    }

    private static Generator<FeeCase> feeCases() {
        return Generator.from(data -> new FeeCase(
                data.generate(grossAmounts()),
                data.generate(feeRates()),
                data.generate(fixedFees()),
                data.generate(Generator.sampledFrom(CurrencyCode.values()))));
    }

    /** Zero, small, large, halfway values (ties) and values up to the long-safe ten-quadrillion range. */
    private static Generator<Long> grossAmounts() {
        LinkedHashMap<Generator<? extends Long>, Integer> weighted = new LinkedHashMap<>();
        weighted.put(Generator.constant(0L), 1);
        weighted.put(Generator.integers(1, 10_000).map(Integer::longValue), 6);
        weighted.put(Generator.integers(1, 1_000_000_000).map(Integer::longValue), 3);
        weighted.put(Generator.integers(1, 200_000).map(i -> i * 10_000L + 5_000), 2);
        weighted.put(Generator.zipWith(Generator.integers(0, 1_000_000_000), Generator.integers(0, 1_000_000),
                (high, low) -> high * 1_000_000L + low), 1);
        return Generator.frequency(weighted);
    }

    /** Rates at the boundaries (0 and 10,000 bps), the tie-prone midpoint and ordinary values. */
    private static Generator<Long> feeRates() {
        LinkedHashMap<Generator<? extends Long>, Integer> weighted = new LinkedHashMap<>();
        weighted.put(Generator.constant(0L), 1);
        weighted.put(Generator.constant(5_000L), 2);
        weighted.put(Generator.constant(10_000L), 1);
        weighted.put(Generator.integers(4_000, 6_000).map(Integer::longValue), 2);
        weighted.put(Generator.integers(1, 10_000).map(Integer::longValue), 6);
        return Generator.frequency(weighted);
    }

    private static Generator<Long> fixedFees() {
        LinkedHashMap<Generator<? extends Long>, Integer> weighted = new LinkedHashMap<>();
        weighted.put(Generator.constant(0L), 5);
        weighted.put(Generator.integers(1, 1_000).map(Integer::longValue), 4);
        weighted.put(Generator.integers(1, 1_000_000).map(Integer::longValue), 1);
        return Generator.frequency(weighted);
    }
}
