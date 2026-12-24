package dev.ledgerline.api.risk;

import dev.ledgerline.api.risk.RiskAssessment.Action;
import dev.ledgerline.api.risk.RiskAssessment.Finding;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The rules themselves: pure functions from a {@link RiskFeatures} snapshot to findings, a score and
 * an action. Every limit is the last value that is still fine, so a rule fires only above it.
 */
public final class RiskEvaluator {

    /** Decimal places shown for averages, z-scores and rates. Rules compare the unrounded values. */
    private static final int SHOWN_SCALE = 4;

    private RiskEvaluator() {
    }

    public static RiskAssessment evaluate(RiskRules rules, RiskFeatures features) {
        List<Finding> findings = List.of(
                velocity(rules.velocity(), features),
                amountZScore(rules.amountZScore(), features),
                countryMismatch(rules.countryMismatch(), features),
                refundRate(rules.refundRate(), features),
                newMerchantLargeTicket(rules.newMerchantLargeTicket(), features));
        int score = findings.stream().filter(Finding::fired).mapToInt(Finding::weight).sum();
        return new RiskAssessment(action(rules.thresholds(), score), score, findings);
    }

    static Action action(RiskRules.Thresholds thresholds, int score) {
        if (score >= thresholds.block()) {
            return Action.BLOCK;
        }
        return score >= thresholds.review() ? Action.REVIEW : Action.ALLOW;
    }

    /**
     * Attempts in the window, counting the payment being judged. The window is half-open: an attempt
     * exactly {@code window} old has left it, so a window of 60 seconds never spans 61 one-second
     * ticks.
     */
    static Finding velocity(RiskRules.Velocity rule, RiskFeatures features) {
        Instant edge = features.now().minus(rule.window());
        long prior = features.priorCardAttempts().stream()
                .filter(attempt -> attempt.isAfter(edge) && !attempt.isAfter(features.now()))
                .count();
        long attempts = prior + 1;
        return finding(RiskRules.Velocity.NAME, rule.weight(),
                values("attempts", attempts),
                values("window_seconds", rule.window().toSeconds(), "max_attempts", rule.maxAttempts()),
                attempts > rule.maxAttempts());
    }

    /**
     * How many standard deviations the amount is above the merchant's average. Only unusually large
     * amounts count. The spread is never taken as smaller than a share of the average, because a
     * merchant with one fixed price has no spread to divide by.
     */
    static Finding amountZScore(RiskRules.AmountZScore rule, RiskFeatures features) {
        RiskFeatures.AmountHistory history = features.amountHistory();
        Map<String, Object> inputs = values("amount_minor", features.amountMinor(),
                "currency", features.currency().name(), "samples", history.samples());
        boolean fired = false;
        if (history.samples() >= rule.minSamples()) {
            BigDecimal spread = history.standardDeviation().max(history.mean().multiply(rule.minSpreadRatio()));
            BigDecimal distance = BigDecimal.valueOf(features.amountMinor()).subtract(history.mean());
            fired = distance.compareTo(rule.maxZScore().multiply(spread)) > 0;
            inputs.put("mean_minor", shown(history.mean()));
            inputs.put("spread_minor", shown(spread));
            inputs.put("zscore", shown(distance.divide(spread, MathContext.DECIMAL64)));
        }
        return finding(RiskRules.AmountZScore.NAME, rule.weight(), inputs,
                values("window_days", rule.window().toDays(), "min_samples", rule.minSamples(),
                        "max_zscore", rule.maxZScore(), "min_spread_ratio", rule.minSpreadRatio()),
                fired);
    }

    static Finding countryMismatch(RiskRules.CountryMismatch rule, RiskFeatures features) {
        return finding(RiskRules.CountryMismatch.NAME, rule.weight(),
                values("card_country", features.cardCountry(), "ip_country", features.ipCountry()),
                values(),
                !features.cardCountry().equalsIgnoreCase(features.ipCountry()));
    }

    static Finding refundRate(RiskRules.RefundRate rule, RiskFeatures features) {
        RiskFeatures.RefundHistory history = features.refundHistory();
        Map<String, Object> inputs = values("succeeded_payments", history.succeededPayments(),
                "refunded_payments", history.refundedPayments());
        boolean fired = false;
        if (history.succeededPayments() >= rule.minSamples()) {
            BigDecimal payments = BigDecimal.valueOf(history.succeededPayments());
            BigDecimal refunded = BigDecimal.valueOf(history.refundedPayments());
            fired = refunded.compareTo(rule.maxRate().multiply(payments)) > 0;
            inputs.put("rate", shown(refunded.divide(payments, MathContext.DECIMAL64)));
        }
        return finding(RiskRules.RefundRate.NAME, rule.weight(), inputs,
                values("window_days", rule.window().toDays(), "min_samples", rule.minSamples(),
                        "max_rate", rule.maxRate()),
                fired);
    }

    /** A merchant is new until it is exactly {@code maxAge} old. */
    static Finding newMerchantLargeTicket(RiskRules.NewMerchantLargeTicket rule, RiskFeatures features) {
        Duration age = Duration.between(features.merchantCreatedAt(), features.now());
        long maxAmountMinor = rule.maxAmountMinor().get(features.currency());
        return finding(RiskRules.NewMerchantLargeTicket.NAME, rule.weight(),
                values("merchant_age_days", Math.max(0, age.toDays()), "amount_minor", features.amountMinor(),
                        "currency", features.currency().name()),
                values("max_age_days", rule.maxAge().toDays(), "max_amount_minor", maxAmountMinor),
                age.compareTo(rule.maxAge()) < 0 && features.amountMinor() > maxAmountMinor);
    }

    private static Finding finding(String rule, int weight, Map<String, Object> inputs,
                                   Map<String, Object> thresholds, boolean fired) {
        return new Finding(rule, weight, inputs, thresholds, fired);
    }

    private static BigDecimal shown(BigDecimal value) {
        return value.setScale(SHOWN_SCALE, RoundingMode.HALF_UP);
    }

    /** Alternating names and values, kept in the order given so a stored decision reads naturally. */
    private static Map<String, Object> values(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }
}
