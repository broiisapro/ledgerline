package dev.ledgerline.api.ledger;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.LedgerService;
import io.micrometer.core.instrument.MeterRegistry;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@link LedgerServiceContractTest} suite against the Postgres engine. Every test gets a fresh
 * merchant, so the suite's "empty ledger" assumption holds without touching the append-only journal
 * of earlier tests in the same container.
 */
class JooqLedgerServiceContractTest extends PostgresIT implements LedgerServiceContractTest {

    @Autowired
    private DSLContext dsl;

    @Autowired
    private LedgerWriter writer;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private ConcurrencyRetryPolicy retryPolicy;

    @Autowired
    private ConcurrencyStrategy strategy;

    @Autowired
    private JdbcTemplate jdbc;

    private MerchantId merchant;
    private TestClock clock;
    private JooqLedgerService ledger;

    @BeforeEach
    void setUp() {
        merchant = ids.merchantId();
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(), "ledger contract");
        clock = TestClock.at(START);
        ledger = new JooqLedgerService(dsl, writer, clock, retryPolicy, transactions, ids, metrics, strategy)
                .forMerchant(merchant);
    }

    @Override
    public LedgerService ledger() {
        return ledger;
    }

    @Override
    public TestClock clock() {
        return clock;
    }

    @Test
    void projectionsStayConsistentWithTheRawPostings() {
        Account source = account("source", AccountType.ASSET);
        Account sink = account("sink", AccountType.ASSET);
        Account equity = account("opening_equity", AccountType.EQUITY);
        LedgerServiceContractTest.posted(ledger().post(LedgerServiceContractTest.opening(source.id(), equity.id(), 1000)));
        LedgerServiceContractTest.posted(ledger().post(LedgerServiceContractTest.transfer(source.id(), sink.id(), 250)));

        ProjectionConsistency.assertMatches(jdbc, merchant);
    }
}
