package dev.ledgerline.core;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Platform fee arithmetic (FR-1.12):
 *
 * <pre>
 *   fee = round_half_even(gross * fee_bps / 10_000) + fixed_fee_minor
 *   net = gross - fee
 * </pre>
 *
 * <p>The split is never rounded twice: only the percentage part is rounded, and the net is always
 * {@code gross - fee}, so the two sides can never drift apart by a minor unit.
 */
public final class FeeCalculator {

    public static final long BPS_DENOMINATOR = 10_000L;

    private FeeCalculator() {
    }

    /** The fee and the amount that stays with the merchant. */
    public record Split(long feeMinor, long netMinor) {

        /** Net plus fee, which must equal the gross the split was computed from. */
        public long grossMinor() {
            return Math.addExact(feeMinor, netMinor);
        }
    }

    public static long feeMinor(long grossMinor, long feeBps, long fixedFeeMinor) {
        if (grossMinor < 0) {
            throw new IllegalArgumentException("fee is defined on a non-negative gross: " + grossMinor);
        }
        if (feeBps < 0) {
            throw new IllegalArgumentException("fee bps can never be negative: " + feeBps);
        }
        if (fixedFeeMinor < 0) {
            throw new IllegalArgumentException("fixed fee can never be negative: " + fixedFeeMinor);
        }
        BigDecimal percentage = BigDecimal.valueOf(grossMinor)
                .multiply(BigDecimal.valueOf(feeBps))
                .divide(BigDecimal.valueOf(BPS_DENOMINATOR), 0, RoundingMode.HALF_EVEN);
        return Math.addExact(percentage.longValueExact(), fixedFeeMinor);
    }

    public static long netMinor(long grossMinor, long feeMinor) {
        return Math.subtractExact(grossMinor, feeMinor);
    }

    public static Split split(long grossMinor, long feeBps, long fixedFeeMinor) {
        long fee = feeMinor(grossMinor, feeBps, fixedFeeMinor);
        return new Split(fee, netMinor(grossMinor, fee));
    }
}
