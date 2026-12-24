package dev.ledgerline.api.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.ledgerline.api.risk.RiskAssessment.Action;
import dev.ledgerline.api.risk.RiskAssessment.Finding;
import dev.ledgerline.core.CurrencyCode;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Each shipped rule just below, at and above its limit, and how the score becomes an action. */
class RiskEvaluatorTest {

    private static final RiskRules RULES = RiskRulesLoader.fromClasspath();

    @Test
    void anOrdinaryPaymentIsAllowedWithEveryRuleExplained() {
        RiskAssessment assessment = RiskEvaluator.evaluate(RULES, RiskFixtures.ordinary());

        assertEquals(Action.ALLOW, assessment.action());
        assertEquals(0, assessment.score());
        assertEquals(List.of("velocity_card_fingerprint", "amount_zscore", "country_mismatch", "refund_rate",
                "new_merchant_large_ticket"), assessment.findings().stream().map(Finding::rule).toList());
        assertEquals(List.of(), fired(assessment));
    }

    @ParameterizedTest(name = "{0} earlier attempts -> fired={1}")
    @CsvSource({"0, false", "9, false", "10, true", "50, true"})
    void velocityFiresAboveTheAllowedAttempts(int prior, boolean fires) {
        RiskFeatures features = RiskFixtures.withAttempts(
                Collections.nCopies(prior, RiskFixtures.NOW.minusSeconds(5)));

        assertOnly("velocity_card_fingerprint", fires, Action.BLOCK, features);
    }

    @ParameterizedTest(name = "amount {0}, {1} samples, mean {2}, deviation {3} -> fired={4}")
    @CsvSource({
            // four deviations of 1,000 above 5,000 is still fine, one cent more is not
            "9000, 100, 5000, 1000, false",
            "9001, 100, 5000, 1000, true",
            // too few payments to know what is usual
            "900000, 19, 5000, 1000, false",
            "900000, 20, 5000, 1000, true",
            // unusually small amounts are not a risk
            "1, 100, 5000, 1000, false",
            // one fixed price: the spread is taken as a tenth of the average
            "5001, 100, 5000, 0, false",
            "7000, 100, 5000, 0, false",
            "7001, 100, 5000, 0, true",
    })
    void zScoreFiresFarAboveTheMerchantsUsualAmount(long amount, int samples, String mean, String deviation,
                                                    boolean fires) {
        assertOnly("amount_zscore", fires, Action.REVIEW,
                RiskFixtures.withAmount(amount, RiskFixtures.history(samples, mean, deviation)));
    }

    @ParameterizedTest(name = "card {0}, address {1} -> fired={2}")
    @CsvSource({"CA, CA, false", "CA, ca, false", "US, CA, true", "CA, US, true"})
    void countryMismatchFiresWhenTheCountriesDiffer(String card, String ip, boolean fires) {
        assertOnly("country_mismatch", fires, Action.REVIEW, RiskFixtures.withCountries(card, ip));
    }

    /** The refund rate only adds to a score: alone it stays below review. */
    @ParameterizedTest(name = "{1} of {0} refunded -> fired={2}")
    @CsvSource({"100, 25, false", "100, 26, true", "19, 19, false", "20, 6, true", "0, 0, false"})
    void refundRateFiresAboveTheAllowedShare(int succeeded, int refunded, boolean fires) {
        assertOnly("refund_rate", fires, Action.ALLOW, RiskFixtures.withRefunds(succeeded, refunded));
    }

    @ParameterizedTest(name = "{0} old, {1} {2} -> fired={3}")
    @CsvSource({
            "P6D, 100000, CAD, false",
            "P6D, 100001, CAD, true",
            "PT0S, 100001, CAD, true",
            "PT167H59M59S, 100001, CAD, true",
            "P7D, 100001, CAD, false",
            // the limit belongs to the currency
            "P6D, 100001, JPY, false",
            "P6D, 110001, JPY, true",
            "P6D, 75001, USD, true",
            "P6D, 70001, EUR, true",
    })
    void newMerchantLargeTicketFiresForBothTogether(Duration age, long amount, CurrencyCode currency,
                                                    boolean fires) {
        assertOnly("new_merchant_large_ticket", fires, Action.REVIEW,
                RiskFixtures.newMerchant(age, amount, currency));
    }

    @ParameterizedTest(name = "score {0} -> {1}")
    @CsvSource({"0, ALLOW", "49, ALLOW", "50, REVIEW", "99, REVIEW", "100, BLOCK", "280, BLOCK"})
    void theScoreDecidesTheAction(int score, Action action) {
        assertEquals(action, RiskEvaluator.action(RULES.thresholds(), score));
    }

    @Test
    void weightsOfFiredRulesAddUp() {
        RiskFeatures mismatch = RiskFixtures.withCountries("US", "CA");
        RiskFeatures outsizedToo = new RiskFeatures(mismatch.now(), 50_000, mismatch.currency(),
                mismatch.cardCountry(), mismatch.ipCountry(), mismatch.merchantCreatedAt(), List.of(),
                mismatch.amountHistory(), mismatch.refundHistory());

        RiskAssessment assessment = RiskEvaluator.evaluate(RULES, outsizedToo);

        assertEquals(List.of("amount_zscore", "country_mismatch"), fired(assessment));
        assertEquals(100, assessment.score());
        assertEquals(Action.BLOCK, assessment.action());
    }

    @Test
    void aFindingCarriesWhatItSawAndItsLimits() {
        Finding finding = finding("amount_zscore",
                RiskEvaluator.evaluate(RULES, RiskFixtures.withAmount(10_000, RiskFixtures.history(100, "5000", "1000"))));

        assertEquals(Map.of("amount_minor", 10_000L, "currency", "CAD", "samples", 100,
                "mean_minor", new BigDecimal("5000.0000"), "spread_minor", new BigDecimal("1000.0000"),
                "zscore", new BigDecimal("5.0000")), finding.inputs());
        assertEquals(Map.of("window_days", 30L, "min_samples", 20, "max_zscore", new BigDecimal("4.0"),
                "min_spread_ratio", new BigDecimal("0.1")), finding.thresholds());
    }

    /** Without enough history there is no z-score, so none may be shown. */
    @Test
    void aFindingWithoutEnoughHistoryShowsNoMeasurement() {
        Finding finding = finding("amount_zscore", RiskEvaluator.evaluate(RULES,
                RiskFixtures.withAmount(10_000, RiskFeatures.AmountHistory.NONE)));

        assertFalse(finding.inputs().containsKey("zscore"), finding.inputs().toString());
    }

    private static void assertOnly(String rule, boolean fires, Action whenFired, RiskFeatures features) {
        RiskAssessment assessment = RiskEvaluator.evaluate(RULES, features);

        assertEquals(fires ? List.of(rule) : List.of(), fired(assessment));
        assertEquals(fires ? whenFired : Action.ALLOW, assessment.action());
    }

    private static List<String> fired(RiskAssessment assessment) {
        return assessment.findings().stream().filter(Finding::fired).map(Finding::rule).toList();
    }

    private static Finding finding(String rule, RiskAssessment assessment) {
        return assessment.findings().stream().filter(f -> f.rule().equals(rule)).findFirst().orElseThrow();
    }
}
