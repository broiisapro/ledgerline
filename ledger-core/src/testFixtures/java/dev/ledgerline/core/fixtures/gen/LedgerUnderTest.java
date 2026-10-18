package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.LedgerService;
import java.util.Optional;

/**
 * The ledger one property scenario runs against: a fresh instance is created for every scenario.
 *
 * <p>The abstraction is the seam between the tiers. The in-memory tier uses a single reference
 * ledger; the Wave 2 Postgres tier returns a {@code JooqLedgerService} from {@link #ledger()} and
 * the in-memory reference model from {@link #reference()}, and the session feeds every operation to
 * both and compares their state after every step (the FR-1.25 differential check).
 * {@link DifferentialInMemoryLedgerUnderTest} proves the differential machinery with the
 * in-memory ledger on both sides.
 */
public interface LedgerUnderTest extends AutoCloseable {

    LedgerService ledger();

    /**
     * A second, independent implementation fed the same operations for the differential check;
     * empty when {@link #ledger()} is itself the only implementation under test.
     */
    default Optional<LedgerService> reference() {
        return Optional.empty();
    }

    @Override
    default void close() {
    }
}
