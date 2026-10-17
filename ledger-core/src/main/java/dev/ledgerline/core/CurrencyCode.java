package dev.ledgerline.core;

/**
 * ISO 4217 currencies supported in Phase 1.
 *
 * <p>The minor-unit exponent is data, never an assumption: a currency is only ever scaled by
 * {@link #minorUnitExponent()}. JPY has exponent 0 and exists in the table precisely so that
 * code which assumes two decimals fails in tests.
 */
public enum CurrencyCode {
    CAD(2),
    USD(2),
    EUR(2),
    JPY(0);

    private final int minorUnitExponent;

    CurrencyCode(int minorUnitExponent) {
        this.minorUnitExponent = minorUnitExponent;
    }

    /** Number of decimal places between the minor unit and the major unit (JPY: 0). */
    public int minorUnitExponent() {
        return minorUnitExponent;
    }
}
