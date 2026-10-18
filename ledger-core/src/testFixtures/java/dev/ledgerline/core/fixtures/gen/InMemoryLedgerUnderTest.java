package dev.ledgerline.core.fixtures.gen;

import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.InMemoryLedger;
import dev.ledgerline.core.fixtures.LedgerFixtures;
import dev.ledgerline.core.fixtures.LedgerFixtures.MutableClock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The in-memory {@link LedgerUnderTest}: the reference ledger with predictable, deterministic ids
 * and a clock the caller can pin, so iterations are reproducible.
 */
public final class InMemoryLedgerUnderTest implements LedgerUnderTest {

    private final MutableClock clock;
    private final InMemoryLedger ledger;
    private final AtomicLong accountIds = new AtomicLong();
    private final AtomicLong entryIds = new AtomicLong();

    public InMemoryLedgerUnderTest(Instant start) {
        this(LedgerFixtures.mutableClock(Objects.requireNonNull(start, "start")));
    }

    public InMemoryLedgerUnderTest(MutableClock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ledger = new InMemoryLedger(clock,
                () -> LedgerFixtures.accountId(accountIds.incrementAndGet()),
                () -> LedgerFixtures.entryId(entryIds.incrementAndGet()));
    }

    public MutableClock clock() {
        return clock;
    }

    @Override
    public LedgerService ledger() {
        return ledger;
    }
}
