package dev.ledgerline.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void addsAndSubtractsInTheSameCurrency() {
        Money ten = Money.of(10, CurrencyCode.CAD);
        assertEquals(Money.of(15, CurrencyCode.CAD), ten.plus(Money.of(5, CurrencyCode.CAD)));
        assertEquals(Money.of(5, CurrencyCode.CAD), ten.minus(Money.of(5, CurrencyCode.CAD)));
        assertEquals(Money.of(-10, CurrencyCode.CAD), ten.negate());
    }

    @Test
    void mixingCurrenciesIsAnError() {
        Money cad = Money.of(10, CurrencyCode.CAD);
        Money usd = Money.of(10, CurrencyCode.USD);
        assertThrows(CurrencyMismatchException.class, () -> cad.plus(usd));
        assertThrows(CurrencyMismatchException.class, () -> cad.minus(usd));
    }

    @Test
    void zeroAndSignHelpers() {
        assertTrue(Money.zero(CurrencyCode.JPY).isZero());
        assertFalse(Money.of(1, CurrencyCode.JPY).isZero());
        assertTrue(Money.of(-1, CurrencyCode.CAD).isNegative());
    }

    @Test
    void overflowIsLoudRatherThanSilent() {
        Money huge = Money.of(Long.MAX_VALUE, CurrencyCode.USD);
        assertThrows(ArithmeticException.class, () -> huge.plus(Money.of(1, CurrencyCode.USD)));
    }

    @Test
    void majorUnitsUseTheCurrencyExponent() {
        assertEquals(new BigDecimal("12.34"), Money.of(1234, CurrencyCode.EUR).toMajorUnits());
        assertEquals(new BigDecimal("1234"), Money.of(1234, CurrencyCode.JPY).toMajorUnits());
    }
}
