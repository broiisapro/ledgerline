package dev.ledgerline.sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * FR-1.11 and FR-1.13: the allowlist is data, and it has to stay in the shape the engine and the
 * tests expect. This test reads the same file the engine ships.
 */
class TestCardsTest {

    private static final Set<String> BEHAVIOURS = Set.of(
            "success",
            "decline_generic",
            "decline_insufficient_funds",
            "dispute_after_success",
            "timeout");

    private static final List<String> DOCUMENTED_PANS = List.of(
            "4242424242424242",
            "4000000000000002",
            "4000000000009995",
            "4000000000000259",
            "4000000000000119");

    private static final List<String> DOCUMENTED_TOKENS = List.of(
            "pm_test_visa",
            "pm_test_decline_generic",
            "pm_test_decline_insufficient_funds",
            "pm_test_timeout",
            "pm_test_dispute");

    private final Map<String, Object> allowlist = load();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load() {
        try (InputStream in = TestCardsTest.class.getResourceAsStream("/test-cards.yaml")) {
            assertThat(in).as("test-cards.yaml must be on the classpath").isNotNull();
            return new Yaml().load(in);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Test
    void theDocumentedPanListIsComplete() {
        List<Map<String, Object>> cards = cards();

        assertThat(cards).extracting(card -> card.get("pan"))
                .containsExactlyElementsOf(DOCUMENTED_PANS);
        assertThat(cards).allSatisfy(card -> {
            assertThat(card.get("brand")).isNotNull();
            assertThat(String.valueOf(card.get("pan"))).hasSize(16);
        });
    }

    @Test
    void everyBehaviourIsInTheDocumentedVocabulary() {
        assertThat(allEntries()).allSatisfy(entry ->
                assertThat(String.valueOf(entry.get("behaviour"))).isIn(BEHAVIOURS));
    }

    @Test
    void aDeclineAlwaysCarriesTheCodeTheSimulatorReturns() {
        assertThat(allEntries())
                .filteredOn(entry -> String.valueOf(entry.get("behaviour")).startsWith("decline_"))
                .isNotEmpty()
                .allSatisfy(entry -> assertThat(entry.get("decline_code"))
                        .as("a decline must say why it declined")
                        .isNotNull());

        assertThat(allEntries())
                .filteredOn(entry -> !String.valueOf(entry.get("behaviour")).startsWith("decline_"))
                .allSatisfy(entry -> assertThat(entry.get("decline_code")).isNull());
    }

    @Test
    void theTokenAliasesAreTheFiveOfFr111() {
        assertThat(entries("tokens")).extracting(entry -> entry.get("token"))
                .containsExactlyElementsOf(DOCUMENTED_TOKENS);
    }

    @Test
    void noRealCardNumberCanBeAddedByAccident() {
        // every number in the file is a published test number, and the file says so in its header
        assertThat(entries("cards")).isNotEmpty();
        assertThat(cards()).extracting(card -> String.valueOf(card.get("pan")))
                .allSatisfy(pan -> assertThat(pan).matches("(4000[0-9]{12})|(4242424242424242)"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> cards() {
        return (List<Map<String, Object>>) allowlist.get("cards");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> entries(String key) {
        return (List<Map<String, Object>>) allowlist.get(key);
    }

    private List<Map<String, Object>> allEntries() {
        return java.util.stream.Stream.concat(cards().stream(), entries("tokens").stream())
                .collect(Collectors.toList());
    }
}
