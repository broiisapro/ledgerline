package dev.ledgerline.api.risk;

import dev.ledgerline.core.CurrencyCode;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

/**
 * One version of the risk rules, as {@link RiskRulesLoader} read it from YAML. Every value has been
 * checked by the loader, so the evaluation never meets a missing limit or a currency without one.
 */
public record RiskRules(String version, Thresholds thresholds, Velocity velocity, AmountZScore amountZScore,
                        CountryMismatch countryMismatch, RefundRate refundRate,
                        NewMerchantLargeTicket newMerchantLargeTicket) {

    /** The lowest score that sends a payment to review, and the lowest that blocks it. */
    public record Thresholds(int review, int block) {
    }

    public record Velocity(int weight, Duration window, int maxAttempts) {
        public static final String NAME = "velocity_card_fingerprint";
    }

    public record AmountZScore(int weight, Duration window, int minSamples, BigDecimal maxZScore,
                               BigDecimal minSpreadRatio) {
        public static final String NAME = "amount_zscore";
    }

    public record CountryMismatch(int weight) {
        public static final String NAME = "country_mismatch";
    }

    public record RefundRate(int weight, Duration window, int minSamples, BigDecimal maxRate) {
        public static final String NAME = "refund_rate";
    }

    public record NewMerchantLargeTicket(int weight, Duration maxAge, Map<CurrencyCode, Long> maxAmountMinor) {
        public static final String NAME = "new_merchant_large_ticket";

        public NewMerchantLargeTicket {
            maxAmountMinor = Map.copyOf(maxAmountMinor);
        }
    }
}
