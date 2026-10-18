package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.InMemoryLedger;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.fixtures.LedgerFixtures;
import dev.ledgerline.core.fixtures.LedgerFixtures.MutableClock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The differential {@link LedgerUnderTest} stub: two independent in-memory ledgers with separate
 * id generators and the same clock, fed the same operations by the session. It proves the seam the
 * Wave 2 Postgres tier reuses — the Postgres under-test swaps the primary for the jOOQ ledger and
 * keeps the in-memory reference.
 */
public final class DifferentialInMemoryLedgerUnderTest implements LedgerUnderTest {

    private final InMemoryLedger primary;
    private final InMemoryLedger reference;

    public DifferentialInMemoryLedgerUnderTest(Instant start) {
        this(LedgerFixtures.mutableClock(Objects.requireNonNull(start, "start")));
    }

    public DifferentialInMemoryLedgerUnderTest(MutableClock clock) {
        Objects.requireNonNull(clock, "clock");
        this.primary = ledger(clock);
        this.reference = ledger(clock);
    }

    private static InMemoryLedger ledger(MutableClock clock) {
        AtomicLong accountIds = new AtomicLong();
        AtomicLong entryIds = new AtomicLong();
        return new InMemoryLedger(clock,
                () -> LedgerFixtures.accountId(accountIds.incrementAndGet()),
                () -> LedgerFixtures.entryId(entryIds.incrementAndGet()));
    }

    @Override
    public LedgerService ledger() {
        return primary;
    }

    @Override
    public Optional<LedgerService> reference() {
        return Optional.of(reference);
    }
}
