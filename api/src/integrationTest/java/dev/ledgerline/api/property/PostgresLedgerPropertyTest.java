package dev.ledgerline.api.property;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.core.fixtures.gen.LedgerPropertyRunner;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * FR-1.25's Postgres tier: the same jetCheck command sequences the in-memory suite runs, but against
 * a Postgres-backed {@code JooqLedgerService} with an {@code InMemoryLedger} as the differential
 * reference. After every step the shared harness asserts the entry and trial-balance invariants, the
 * balances equal the sums recomputed from the raw postings, {@code verifyIntegrity()} holds, and the
 * two implementations agree on every balance, the trial balance and every entry (differential).
 *
 * <p>Runs in the PR tier inside {@code ./gradlew check} (default at least 10,000 operations) and in
 * the nightly tier under {@code ./gradlew :api:propertyTestNightly -Pledgerline.prop.ops=1000000}.
 * {@code -Pledgerline.prop.seed} reproduces a run; the printed line records the budget and the seed.
 */
@Tag("property")
class PostgresLedgerPropertyTest extends PostgresIT {

    private static final Instant START = Instant.parse("2026-10-17T12:00:00Z");
    private static final long PR_TIER_OPERATIONS = 10_000;
    /**
     * A scenario here is a Postgres round trip per operation (the in-memory tier is free), and the
     * runner stops only at a batch boundary, so the batch is small enough that the run overshoots
     * the 10,000-operation budget by roughly a quarter rather than two thirds (FR-1.25 bounds the
     * PR tier's wall time).
     */
    private static final int PR_TIER_SEQUENCES_PER_BATCH = 250;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void randomOperationSequencesPreserveEveryLedgerInvariantOnPostgres() {
        // the task sets the Postgres budget (10,000 PR tier, 1,000,000 nightly; #84); the fallback
        // is the PR number so a direct IDE run is still a real run
        long operationsTarget = Long.getLong("ledgerline.prop.postgres.ops", PR_TIER_OPERATIONS);
        long seed = Long.getLong("ledgerline.prop.seed", 1L);
        LedgerPropertyRunner.run(operationsTarget, seed, PR_TIER_SEQUENCES_PER_BATCH,
                () -> JooqLedgerUnderTest.create(ledgers, ids, jdbc, START));
    }
}
