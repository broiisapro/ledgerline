package dev.ledgerline.core.property;

import dev.ledgerline.core.fixtures.gen.InMemoryLedgerUnderTest;
import dev.ledgerline.core.fixtures.gen.LedgerPropertyRunner;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The in-memory half of the projection-consistency property (FR-1.25, FR-1.8): random operation
 * sequences run through the shared stateful harness, which compares every account's balance
 * projection with the sums recomputed from the raw postings after <em>every</em> step. The
 * Postgres half runs in the api module's property tier; a deliberately stale projection makes this fail.
 */
@Tag("property")
class ProjectionConsistencyPropertyTest {

    private static final Instant START = Instant.parse("2026-10-17T12:00:00Z");
    private static final long OPERATIONS = 10_000;

    @Test
    void theProjectionEqualsRecomputedSumsAfterEveryStep() {
        LedgerPropertyRunner.run(OPERATIONS, 42, () -> new InMemoryLedgerUnderTest(START));
    }
}
