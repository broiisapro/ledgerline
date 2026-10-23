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
 * The Postgres variant of {@code ProjectionConsistencyPropertyTest} (FR-1.8, FR-1.25): random
 * operation sequences run through the shared harness against a Postgres-backed ledger, and after
 * every step every account's {@code account_balances} projection — the row the API reads — must
 * equal the sums recomputed from the raw postings (the harness reads {@code balances()} and
 * {@code verifyIntegrity()} on the same service a request would).
 *
 * <p>A deliberately stale projection makes this fail; the differential reference (an
 * {@code InMemoryLedger}) additionally proves the two implementations agree, so the projection
 * cannot drift into agreement with a broken model.
 */
@Tag("property")
class PostgresProjectionConsistencyPropertyTest extends PostgresIT {

    private static final Instant START = Instant.parse("2026-10-17T12:00:00Z");
    /** The in-memory variant's shape, sized for the PR pipeline: every step is checked either way. */
    private static final long OPERATIONS = 2_000;
    private static final int SEQUENCES_PER_BATCH = 50;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void theProjectionEqualsRecomputedSumsAfterEveryStepOnPostgres() {
        LedgerPropertyRunner.run(OPERATIONS, 42, SEQUENCES_PER_BATCH,
                () -> JooqLedgerUnderTest.create(ledgers, ids, jdbc, START));
    }
}
