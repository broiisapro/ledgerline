package dev.ledgerline.api.seed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Proves that the Gradle switches in {@code ll.integration-test} reach the test JVM. The two tagged
 * tests only run when their switch is on, so each one failing or missing shows a broken switch.
 */
class BuildSwitchesTest {

    @Test
    @Tag("streaming")
    void streamingSwitchReachesTheTests() {
        assertEquals("true", System.getProperty("ledgerline.streaming"));
    }

    @Test
    @Tag("failover")
    void failoverSwitchReachesTheTests() {
        assertEquals("true", System.getProperty("ledgerline.failover"));
    }

    @Test
    void concurrencySwitchReachesTheApplicationProperty() {
        String strategy = System.getProperty("ledgerline.concurrency");
        assertEquals(strategy, System.getProperty("ledgerline.ledger.concurrency"));
        assertTrue(strategy == null || Set.of("optimistic", "serializable", "pessimistic").contains(strategy),
                () -> "unexpected strategy " + strategy);
    }
}
