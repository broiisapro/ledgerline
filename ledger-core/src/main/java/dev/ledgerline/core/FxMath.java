package dev.ledgerline.core;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * FX arithmetic (FR-1.9): rates are {@link BigDecimal} at an explicit scale of
 * {@link #RATE_SCALE} decimal places, and conversion rounds exactly once, with
 * {@link RoundingMode#HALF_EVEN}, at the target currency's minor unit.
 *
 * <p>Minor units are not the same size in every currency, so the exponent of both currencies takes
 * part in the conversion: converting 100 JPY into CAD is not the same as converting 100 CAD cents.
 */
public final class FxMath {

    /** Quote rates are decimal strings with 8 decimal places (FR-1.9). */
    public static final int RATE_SCALE = 8;

    private FxMath() {
    }

    /** Parses a rate at exactly {@link #RATE_SCALE} decimals; more precision than that is an error. */
    public static BigDecimal rate(String decimalString) {
        return new BigDecimal(decimalString).setScale(RATE_SCALE);
    }

    /** Parses a rate that may have fewer decimals than {@link #RATE_SCALE}, padding with zeros. */
    public static BigDecimal rateRounded(String decimalString) {
        return new BigDecimal(decimalString).setScale(RATE_SCALE, RoundingMode.HALF_EVEN);
    }

    /**
     * Converts a minor-unit amount from one currency to another at the given rate, rounding
     * HALF_EVEN to the target's minor unit.
     */
    public static long convert(long fromAmountMinor, CurrencyCode from, CurrencyCode to, BigDecimal rate) {
        if (rate.signum() <= 0) {
            throw new IllegalArgumentException("rate must be positive: " + rate);
        }
        BigDecimal factor = BigDecimal.ONE.movePointRight(to.minorUnitExponent() - from.minorUnitExponent());
        return BigDecimal.valueOf(fromAmountMinor)
                .multiply(rate)
                .multiply(factor)
                .setScale(0, RoundingMode.HALF_EVEN)
                .longValueExact();
    }

    /** The rate implied by converting {@code fromAmountMinor} into {@code toAmountMinor}, 8 dp. */
    public static BigDecimal impliedRate(long fromAmountMinor, CurrencyCode from, long toAmountMinor,
                                         CurrencyCode to) {
        BigDecimal factor = BigDecimal.ONE.movePointRight(to.minorUnitExponent() - from.minorUnitExponent());
        return BigDecimal.valueOf(toAmountMinor)
                .divide(BigDecimal.valueOf(fromAmountMinor).multiply(factor), RATE_SCALE, RoundingMode.HALF_EVEN);
    }
}
