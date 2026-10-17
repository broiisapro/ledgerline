package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/**
 * FR-1.9: rates are decimal with 8 places, conversion rounds exactly once with HALF_EVEN at the
 * target currency's minor unit, and the two currencies' exponents both matter.
 */
class FxMathTest {

    @Test
    void convertsBetweenCurrenciesWithTheSameExponent() {
        // 100.00 USD -> 136.50 CAD at 1.36500000.
        assertEquals(13_650, FxMath.convert(10_000, CurrencyCode.USD, CurrencyCode.CAD,
                FxMath.rate("1.36500000")));
    }

    @Test
    void convertingIntoAcurrencyWithoutAMinorUnitDoesNotScaleBy100() {
        // 100.00 EUR -> 100 * 160 = 16 000 JPY (JPY minor units are yen).
        assertEquals(16_000, FxMath.convert(10_000, CurrencyCode.EUR, CurrencyCode.JPY,
                FxMath.rate("160.00000000")));
        // 1 000 JPY -> 6.00 EUR (EUR minor units are cents).
        assertEquals(600, FxMath.convert(1_000, CurrencyCode.JPY, CurrencyCode.EUR,
                FxMath.rate("0.00600000")));
    }

    @Test
    void roundsOnceHalfEvenAtTheTargetMinorUnit() {
        // 100.00 EUR -> 100.5 JPY -> 100 (even neighbour).
        assertEquals(100, FxMath.convert(10_000, CurrencyCode.EUR, CurrencyCode.JPY,
                FxMath.rate("1.00500000")));
        // 150.00 EUR -> 150.75 JPY -> 151.
        assertEquals(151, FxMath.convert(15_000, CurrencyCode.EUR, CurrencyCode.JPY,
                FxMath.rate("1.00500000")));
        // 250.00 EUR -> 251.25 JPY -> 251.
        assertEquals(251, FxMath.convert(25_000, CurrencyCode.EUR, CurrencyCode.JPY,
                FxMath.rate("1.00500000")));
    }

    @Test
    void ratesHaveAnExplicitScale() {
        assertEquals(8, FxMath.RATE_SCALE);
        assertEquals(new BigDecimal("1.36500000"), FxMath.rate("1.365"));
        assertEquals(new BigDecimal("1.36500000"), FxMath.rateRounded("1.365000004"));
        assertThrows(ArithmeticException.class, () -> FxMath.rate("1.365000004"),
                "a rate with more than 8 decimals is a data error, not something to round silently");
    }

    @Test
    void nonsenseRatesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> FxMath.convert(100, CurrencyCode.USD, CurrencyCode.CAD,
                BigDecimal.ZERO));
        assertThrows(IllegalArgumentException.class, () -> FxMath.convert(100, CurrencyCode.USD, CurrencyCode.CAD,
                new BigDecimal("-1.0")));
    }

    @Test
    void impliedRateIsTheInverseOfConversion() {
        BigDecimal rate = FxMath.impliedRate(10_000, CurrencyCode.EUR, 16_000, CurrencyCode.JPY);
        assertEquals(new BigDecimal("160.00000000"), rate);
    }
}
