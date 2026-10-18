package dev.ledgerline.core.property;

import dev.ledgerline.core.fixtures.gen.InMemoryLedgerUnderTest;
import dev.ledgerline.core.fixtures.gen.LedgerPropertyRunner;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * FR-1.25 stateful property suite against the in-memory reference ledger: random sequences of
 * account creation, balanced and deliberately faulty posts, holds, FX conversions and reversals,
 * with every invariant checked after every step.
 *
 * <p>Runs in the PR tier under {@code ./gradlew :ledger-core:propertyTest} (at least 100,000
 * operations) and in the nightly tier under {@code ./gradlew :ledger-core:propertyTestNightly}
 * (at least 1,000,000). {@code -Pledgerline.prop.ops} and {@code -Pledgerline.prop.seed} select
 * the budget and the seed; the printed {@code PROPERTY RUN} line records both.
 */
@Tag("property")
class InMemoryLedgerPropertyTest {

    private static final Instant START = Instant.parse("2026-10-17T12:00:00Z");

    @Test
    void randomOperationSequencesPreserveEveryLedgerInvariant() {
        long operationsTarget = Long.getLong("ledgerline.prop.ops", 100_000L);
        long seed = Long.getLong("ledgerline.prop.seed", 1L);
        LedgerPropertyRunner.run(operationsTarget, seed, () -> new InMemoryLedgerUnderTest(START));
    }
}
