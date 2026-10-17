package dev.ledgerline.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * An amount in minor units of one currency.
 *
 * <p>Money is never a floating-point value: the amount is a {@code long} of minor units and the
 * scale comes from {@link CurrencyCode#minorUnitExponent()}. Mixing currencies throws
 * {@link CurrencyMismatchException} rather than producing a wrong number.
 */
public record Money(long minor, CurrencyCode currency) {

    public Money {
        Objects.requireNonNull(currency, "currency");
    }

    public static Money of(long minor, CurrencyCode currency) {
        return new Money(minor, currency);
    }

    public static Money zero(CurrencyCode currency) {
        return new Money(0, currency);
    }

    /** Sum of two amounts in the same currency. */
    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(minor, other.minor), currency);
    }

    /** Difference of two amounts in the same currency. */
    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(minor, other.minor), currency);
    }

    public Money negate() {
        return new Money(Math.negateExact(minor), currency);
    }

    public boolean isZero() {
        return minor == 0;
    }

    public boolean isNegative() {
        return minor < 0;
    }

    /**
     * The amount in major units, at the currency's exponent (e.g. {@code Money.of(100, JPY)}
     * is {@code 100}, {@code Money.of(100, USD)} is {@code 1.00}).
     */
    public BigDecimal toMajorUnits() {
        return BigDecimal.valueOf(minor, currency.minorUnitExponent());
    }

    /** Parses a decimal major-unit amount into minor units, rounding HALF_EVEN if needed. */
    public static Money ofMajorUnits(String majorUnits, CurrencyCode currency) {
        var value = new BigDecimal(majorUnits);
        var minor = value.movePointRight(currency.minorUnitExponent()).setScale(0, RoundingMode.HALF_EVEN);
        return new Money(minor.longValueExact(), currency);
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other");
        if (currency != other.currency) {
            throw new CurrencyMismatchException(currency, other.currency);
        }
    }

    @Override
    public String toString() {
        return minor + " " + currency;
    }
}
