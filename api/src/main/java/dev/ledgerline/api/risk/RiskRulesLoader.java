package dev.ledgerline.api.risk;

import dev.ledgerline.core.CurrencyCode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * Reads the risk rules from YAML. A file is either completely valid or refused with
 * {@link InvalidRiskRulesException}: a missing rule, a misspelled setting and a repeated one are all
 * errors, because a rule that silently does nothing looks exactly like a rule that finds no fraud.
 *
 * <p>Rules also arrive as text from API callers, so the parser only builds plain YAML values, never
 * a named Java type, and refuses anything longer than {@link #MAX_LENGTH}.
 */
public final class RiskRulesLoader {

    /** Longest accepted document, in characters. The shipped file is about 2,500. */
    public static final int MAX_LENGTH = 65_536;

    private static final String CLASSPATH_RULES = "/risk/rules.yaml";
    private static final int MAX_WEIGHT = 1_000_000;
    private static final int MAX_COUNT = 1_000_000;
    private static final int MAX_WINDOW_SECONDS = 2_592_000;
    private static final int MAX_WINDOW_DAYS = 365;
    private static final int MAX_VERSION_LENGTH = 64;
    private static final int MAX_QUOTED_LENGTH = 40;

    private RiskRulesLoader() {
    }

    /** The rules this build ships. */
    public static RiskRules fromClasspath() {
        try (InputStream in = RiskRulesLoader.class.getResourceAsStream(CLASSPATH_RULES)) {
            if (in == null) {
                throw new IllegalStateException("risk rules not found on the classpath: " + CLASSPATH_RULES);
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot read the risk rules " + CLASSPATH_RULES, failure);
        }
    }

    /**
     * Parses one rules document.
     *
     * @throws InvalidRiskRulesException with every problem found
     */
    public static RiskRules parse(String yaml) {
        if (yaml.length() > MAX_LENGTH) {
            throw new InvalidRiskRulesException(List.of("the file must be at most " + MAX_LENGTH + " characters"));
        }
        if (!(load(yaml) instanceof Map<?, ?> document)) {
            throw new InvalidRiskRulesException(List.of("the file must be a group of settings"));
        }

        List<String> problems = new ArrayList<>();
        Section root = new Section("", document, problems);
        String version = root.text("version", MAX_VERSION_LENGTH);
        RiskRules.Thresholds thresholds = thresholds(root.section("thresholds"), problems);
        Section rules = root.section("rules");
        root.refuseUnknown();

        RiskRules result = new RiskRules(version, thresholds,
                velocity(rules.section(RiskRules.Velocity.NAME)),
                amountZScore(rules.section(RiskRules.AmountZScore.NAME)),
                countryMismatch(rules.section(RiskRules.CountryMismatch.NAME)),
                refundRate(rules.section(RiskRules.RefundRate.NAME)),
                newMerchantLargeTicket(rules.section(RiskRules.NewMerchantLargeTicket.NAME)));
        rules.refuseUnknown();
        if (!problems.isEmpty()) {
            throw new InvalidRiskRulesException(problems);
        }
        return result;
    }

    private static Object load(String yaml) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        try {
            return new Yaml(new SafeConstructor(options)).load(yaml);
        } catch (MarkedYAMLException failure) {
            String line = failure.getProblemMark() == null
                    ? "" : " (line " + (failure.getProblemMark().getLine() + 1) + ")";
            throw new InvalidRiskRulesException(
                    List.of("the file is not valid YAML" + line + ": " + failure.getProblem()));
        } catch (YAMLException failure) {
            throw new InvalidRiskRulesException(List.of("the file is not valid YAML: " + failure.getMessage()));
        }
    }

    private static RiskRules.Thresholds thresholds(Section section, List<String> problems) {
        int before = problems.size();
        int review = section.integer("review", 1, MAX_WEIGHT);
        int block = section.integer("block", 1, MAX_WEIGHT);
        section.refuseUnknown();
        if (problems.size() == before && !section.absent && block <= review) {
            problems.add("thresholds.block: must be above thresholds.review (" + review + "), was " + block);
        }
        return new RiskRules.Thresholds(review, block);
    }

    private static RiskRules.Velocity velocity(Section section) {
        RiskRules.Velocity rule = new RiskRules.Velocity(section.weight(),
                Duration.ofSeconds(section.integer("window_seconds", 1, MAX_WINDOW_SECONDS)),
                section.integer("max_attempts", 1, MAX_COUNT));
        section.refuseUnknown();
        return rule;
    }

    private static RiskRules.AmountZScore amountZScore(Section section) {
        RiskRules.AmountZScore rule = new RiskRules.AmountZScore(section.weight(), section.days("window_days"),
                // a spread needs at least two payments
                section.integer("min_samples", 2, MAX_COUNT),
                section.decimal("max_zscore", 1000),
                section.decimal("min_spread_ratio", 1));
        section.refuseUnknown();
        return rule;
    }

    private static RiskRules.CountryMismatch countryMismatch(Section section) {
        RiskRules.CountryMismatch rule = new RiskRules.CountryMismatch(section.weight());
        section.refuseUnknown();
        return rule;
    }

    private static RiskRules.RefundRate refundRate(Section section) {
        RiskRules.RefundRate rule = new RiskRules.RefundRate(section.weight(), section.days("window_days"),
                section.integer("min_samples", 1, MAX_COUNT),
                section.decimal("max_rate", 1));
        section.refuseUnknown();
        return rule;
    }

    private static RiskRules.NewMerchantLargeTicket newMerchantLargeTicket(Section section) {
        int weight = section.weight();
        Duration maxAge = section.days("max_age_days");
        Section amounts = section.section("max_amount_minor");
        section.refuseUnknown();
        Map<CurrencyCode, Long> maxAmountMinor = new EnumMap<>(CurrencyCode.class);
        for (CurrencyCode currency : CurrencyCode.values()) {
            maxAmountMinor.put(currency, amounts.whole(currency.name(), 1, Long.MAX_VALUE));
        }
        amounts.refuseUnknown();
        return new RiskRules.NewMerchantLargeTicket(weight, maxAge, maxAmountMinor);
    }

    /**
     * One group of settings. Reading a bad value records the problem and returns a placeholder, so
     * the rest of the file is still checked; {@link #parse} throws before a placeholder can escape.
     */
    private static final class Section {

        private final String path;
        private final Map<?, ?> values;
        private final List<String> problems;
        private final Set<String> known = new HashSet<>();
        /** The group itself was missing or not a group: reported once, not again for each setting. */
        private final boolean absent;

        Section(String path, Map<?, ?> values, List<String> problems) {
            this.path = path;
            this.values = values == null ? Map.of() : values;
            this.problems = problems;
            this.absent = values == null;
        }

        Section section(String key) {
            Object value = read(key);
            if (value == null) {
                return new Section(pathOf(key), null, problems);
            }
            if (value instanceof Map<?, ?> map) {
                return new Section(pathOf(key), map, problems);
            }
            problem(key, "must be a group of settings");
            return new Section(pathOf(key), null, problems);
        }

        String text(String key, int maxLength) {
            Object value = read(key);
            if (value == null) {
                return "";
            }
            if (!(value instanceof String text)) {
                problem(key, "must be text in quotes");
                return "";
            }
            if (text.isBlank()) {
                problem(key, "must not be empty");
            } else if (text.length() > maxLength) {
                problem(key, "must be at most " + maxLength + " characters");
            }
            return text;
        }

        int weight() {
            return integer("weight", 0, MAX_WEIGHT);
        }

        Duration days(String key) {
            return Duration.ofDays(integer(key, 1, MAX_WINDOW_DAYS));
        }

        int integer(String key, int min, int max) {
            return (int) whole(key, min, max);
        }

        long whole(String key, long min, long max) {
            Object value = read(key);
            if (value == null) {
                return min;
            }
            if (!(value instanceof Integer || value instanceof Long || value instanceof BigInteger)) {
                problem(key, "must be a whole number, was " + describe(value));
                return min;
            }
            BigInteger number = new BigInteger(value.toString());
            if (number.compareTo(BigInteger.valueOf(min)) < 0 || number.compareTo(BigInteger.valueOf(max)) > 0) {
                problem(key, "must be between " + min + " and " + max + ", was " + describe(value));
                return min;
            }
            return number.longValue();
        }

        BigDecimal decimal(String key, int max) {
            Object value = read(key);
            if (value == null) {
                return BigDecimal.ONE;
            }
            boolean finite = !(value instanceof Double number) || Double.isFinite(number);
            if (!(value instanceof Number) || !finite) {
                problem(key, "must be a number, was " + describe(value));
                return BigDecimal.ONE;
            }
            BigDecimal number = new BigDecimal(value.toString());
            if (number.signum() <= 0 || number.compareTo(BigDecimal.valueOf(max)) > 0) {
                problem(key, "must be above 0 and at most " + max + ", was " + describe(value));
                return BigDecimal.ONE;
            }
            return number;
        }

        void refuseUnknown() {
            for (Object key : values.keySet()) {
                if (!(key instanceof String name) || !known.contains(name)) {
                    problem(describe(key), "is not a known setting");
                }
            }
        }

        private Object read(String key) {
            known.add(key);
            Object value = values.get(key);
            if (value == null && !absent) {
                problem(key, "is missing");
            }
            return value;
        }

        private void problem(String key, String text) {
            problems.add(pathOf(key) + ": " + text);
        }

        private String pathOf(String key) {
            return path.isEmpty() ? key : path + "." + key;
        }

        private static String describe(Object value) {
            if (value instanceof Map<?, ?>) {
                return "a group of settings";
            }
            if (value instanceof Collection<?>) {
                return "a list";
            }
            String text = String.valueOf(value);
            return text.length() <= MAX_QUOTED_LENGTH ? text : text.substring(0, MAX_QUOTED_LENGTH) + "…";
        }
    }
}
