package dev.ledgerline.api.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.core.CurrencyCode;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The rules file: what ships is valid, and a broken file says exactly what is wrong with it. */
class RiskRulesLoaderTest {

    private static final String SHIPPED = shippedRules();

    @Test
    void theShippedRulesLoadWithEveryRule() {
        RiskRules rules = RiskFixtures.shippedRules();

        assertEquals("2026-12-24.2", rules.version());
        assertEquals(new RiskRules.Thresholds(50, 100), rules.thresholds());
        assertEquals(new RiskRules.Velocity(100, Duration.ofSeconds(60), 30), rules.velocity());
        assertEquals(new RiskRules.AmountZScore(50, Duration.ofDays(30), 20, new BigDecimal("4.0"),
                new BigDecimal("0.1")), rules.amountZScore());
        assertEquals(new RiskRules.CountryMismatch(50), rules.countryMismatch());
        assertEquals(new RiskRules.RefundRate(30, Duration.ofDays(30), 20, new BigDecimal("0.25")),
                rules.refundRate());
        assertEquals(50, rules.newMerchantLargeTicket().weight());
        assertEquals(Duration.ofDays(7), rules.newMerchantLargeTicket().maxAge());
        assertEquals(100_000L, rules.newMerchantLargeTicket().maxAmountMinor().get(CurrencyCode.CAD));
        assertEquals(EnumSet.allOf(CurrencyCode.class), rules.newMerchantLargeTicket().maxAmountMinor().keySet());
    }

    @ParameterizedTest(name = "[{index}] {0} -> {1}: {2}")
    @CsvSource(delimiter = '|', textBlock = """
            version: "2026-12-24.2"        | version: 7                    | version: must be text in quotes
            version: "2026-12-24.2"        | version: " "                  | version: must not be empty
            version: "2026-12-24.2"        | versoin: "1"                  | version: is missing
            version: "2026-12-24.2"        | versoin: "1"                  | versoin: is not a known setting
            review: 50                   | review: 0                     | thresholds.review: must be between 1 and 1000000, was 0
            block: 100                   | block: 50                     | thresholds.block: must be above thresholds.review (50), was 50
            window_seconds: 60           | window_seconds: soon          | rules.velocity_card_fingerprint.window_seconds: must be a whole number, was soon
            window_seconds: 60           | window_seconds: 1.5           | rules.velocity_card_fingerprint.window_seconds: must be a whole number, was 1.5
            window_seconds: 60           | window_seconds: 0             | rules.velocity_card_fingerprint.window_seconds: must be between 1 and 2592000, was 0
            max_attempts: 30             | max_attempts: 99999999999999999999 | rules.velocity_card_fingerprint.max_attempts: must be between 1 and 1000000, was 99999999999999999999
            max_zscore: 4.0              | max_zscore: 0                 | rules.amount_zscore.max_zscore: must be above 0 and at most 1000, was 0
            max_zscore: 4.0              | max_zscore: .nan              | rules.amount_zscore.max_zscore: must be a number, was NaN
            min_spread_ratio: 0.10       | min_spread_ratio: 1.5         | rules.amount_zscore.min_spread_ratio: must be above 0 and at most 1, was 1.5
            max_rate: 0.25               | max_rate: -0.1                | rules.refund_rate.max_rate: must be above 0 and at most 1, was -0.1
            JPY: 110000                  | GBP: 110000                   | rules.new_merchant_large_ticket.max_amount_minor.JPY: is missing
            JPY: 110000                  | GBP: 110000                   | rules.new_merchant_large_ticket.max_amount_minor.GBP: is not a known setting
            country_mismatch:            | country_missmatch:            | rules.country_mismatch: is missing
            country_mismatch:            | country_missmatch:            | rules.country_missmatch: is not a known setting
            """)
    void aBrokenValueIsNamedWithItsPath(String original, String replacement, String problem) {
        List<String> problems = problemsOf(replaced(original, replacement));

        assertTrue(problems.contains(problem), "expected \"" + problem + "\" in " + problems);
    }

    @Test
    void everyProblemIsReportedAtOnce() {
        String broken = replaced("review: 50", "review: none").replace("max_attempts: 30", "max_attempts: 0");

        assertEquals(List.of(
                "thresholds.review: must be a whole number, was none",
                "rules.velocity_card_fingerprint.max_attempts: must be between 1 and 1000000, was 0"),
                problemsOf(broken));
    }

    @Test
    void aSectionThatIsNotAMapIsReportedOnce() {
        String broken = replaced("""
                  country_mismatch:
                    weight: 50
                """, """
                  country_mismatch: 50
                """);

        assertEquals(List.of("rules.country_mismatch: must be a group of settings"), problemsOf(broken));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "# only a comment", "just text", "- a\n- list"})
    void aFileWithoutSettingsIsRefused(String yaml) {
        assertEquals(List.of("the file must be a group of settings"), problemsOf(yaml));
    }

    @Test
    void brokenYamlSaysWhereItBreaks() {
        List<String> problems = problemsOf("version: \"1\"\nthresholds: [1, 2\n");

        assertEquals(1, problems.size());
        assertTrue(problems.getFirst().startsWith("the file is not valid YAML (line "), problems.getFirst());
    }

    @Test
    void aRepeatedSettingIsRefusedInsteadOfSilentlyWinning() {
        String broken = replaced("review: 50", "review: 50\n  review: 90");

        assertTrue(problemsOf(broken).getFirst().contains("review"), problemsOf(broken).toString());
    }

    /** Rules arrive over HTTP for a backtest, so a document must never be able to name a Java type. */
    @Test
    void aJavaTypeInTheFileIsRefused() {
        List<String> problems = problemsOf(replaced("version: \"2026-12-24.2\"",
                "version: !!javax.script.ScriptEngineManager []"));

        assertEquals(1, problems.size());
        assertTrue(problems.getFirst().startsWith("the file is not valid YAML"), problems.getFirst());
    }

    @Test
    void anOversizedFileIsRefusedBeforeItIsRead() {
        String huge = SHIPPED + "#".repeat(RiskRulesLoader.MAX_LENGTH);

        assertEquals(List.of("the file must be at most 65536 characters"), problemsOf(huge));
    }

    @Test
    void aWeightOfZeroSwitchesARuleOff() {
        assertEquals(0, RiskRulesLoader.parse(replaced("weight: 30", "weight: 0")).refundRate().weight());
    }

    private static List<String> problemsOf(String yaml) {
        return assertThrows(InvalidRiskRulesException.class, () -> RiskRulesLoader.parse(yaml)).problems();
    }

    /** The shipped rules with one line changed; fails when the line is gone, so no case goes stale. */
    private static String replaced(String original, String replacement) {
        assertTrue(SHIPPED.contains(original), "rules.yaml no longer contains: " + original);
        return SHIPPED.replace(original, replacement);
    }

    private static String shippedRules() {
        try (InputStream in = RiskRulesLoaderTest.class.getResourceAsStream("/risk/rules.yaml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
