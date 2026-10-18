package dev.ledgerline.api.ledger;

import dev.ledgerline.core.InMemoryLedger;
import dev.ledgerline.core.LedgerService;
import org.junit.jupiter.api.BeforeEach;

/**
 * The {@link LedgerServiceContractTest} suite against the in-memory reference model. It runs in the
 * integration test source set only because the suite lives there; no database is involved.
 */
class InMemoryLedgerContractTest implements LedgerServiceContractTest {

    private TestClock clock;
    private InMemoryLedger ledger;

    @BeforeEach
    void setUp() {
        clock = TestClock.at(START);
        ledger = new InMemoryLedger(clock);
    }

    @Override
    public LedgerService ledger() {
        return ledger;
    }

    @Override
    public TestClock clock() {
        return clock;
    }
}
