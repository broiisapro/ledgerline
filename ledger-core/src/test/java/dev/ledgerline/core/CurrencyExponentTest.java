package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The classic payments bug: dividing every amount by 100. The exponent of a currency is data, and
 * JPY has none, so the same integer means something different in each currency.
 */
class CurrencyExponentTest {

    @Test
    void jpyIsNotDividedBy100() {
        assertEquals(0, CurrencyCode.JPY.minorUnitExponent(),
                "JPY has no minor unit: 100 JPY is 100 yen, not 1.00");
        assertEquals(2, CurrencyCode.USD.minorUnitExponent());
        assertEquals(2, CurrencyCode.CAD.minorUnitExponent());
        assertEquals(2, CurrencyCode.EUR.minorUnitExponent());

        Money hundredYen = Money.of(100, CurrencyCode.JPY);
        Money oneDollar = Money.of(100, CurrencyCode.USD);

        assertEquals(new BigDecimal("100"), hundredYen.toMajorUnits());
        assertEquals(new BigDecimal("1.00"), oneDollar.toMajorUnits());
        assertNotEquals(hundredYen.toMajorUnits(), oneDollar.toMajorUnits());

        assertEquals(100, Money.ofMajorUnits("100", CurrencyCode.JPY).minor());
        assertEquals(100, Money.ofMajorUnits("1.00", CurrencyCode.USD).minor());
        assertEquals(1, Money.ofMajorUnits("1", CurrencyCode.JPY).minor());
    }

    @Test
    void everyCurrencyDeclaresItsExponent() {
        Map<CurrencyCode, Integer> exponents = Arrays.stream(CurrencyCode.values())
                .collect(Collectors.toMap(currency -> currency, CurrencyCode::minorUnitExponent));

        assertEquals(Map.of(
                CurrencyCode.CAD, 2,
                CurrencyCode.USD, 2,
                CurrencyCode.EUR, 2,
                CurrencyCode.JPY, 0), exponents);
    }
}
