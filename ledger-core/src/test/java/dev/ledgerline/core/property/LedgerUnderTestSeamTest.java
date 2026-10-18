package dev.ledgerline.core.property;

import dev.ledgerline.core.fixtures.gen.DifferentialInMemoryLedgerUnderTest;
import dev.ledgerline.core.fixtures.gen.LedgerPropertyRunner;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Proves the {@link dev.ledgerline.core.fixtures.gen.LedgerUnderTest} differential seam with the
 * in-memory ledger on both sides: the same random command sequences run against two independent
 * implementations, and every balance, trial balance and entry is compared after every step. The
 * Wave 2 Postgres tier plugs its jOOQ ledger in as the primary and reuses the same machinery.
 */
@Tag("property")
class LedgerUnderTestSeamTest {

    private static final Instant START = Instant.parse("2026-10-17T12:00:00Z");

    @Test
    void theSameSequencesRunAgainstTwoIndependentInMemoryLedgers() {
        long budget = Math.max(10_000, Long.getLong("ledgerline.prop.ops", 100_000L) / 10);
        LedgerPropertyRunner.run(budget, 451, () -> new DifferentialInMemoryLedgerUnderTest(START));
    }
}
