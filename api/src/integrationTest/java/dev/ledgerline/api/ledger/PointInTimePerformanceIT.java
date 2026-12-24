package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.NewAccount;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The FR-1.7 performance check: an account with 100,000 postings answers {@code balancesAsOf} in
 * under 150 ms after warm-up, served by the {@code postings (account_id, effective_at)} index. If
 * this ever fails, the documented next step is daily balance checkpoints in a V1xx migration.
 *
 * <p>The fixture inserts the entries and postings directly as the application role (which holds
 * INSERT on the journal tables) in one transaction; the deferred balance trigger still runs for
 * every row, so the fixture is a real journal, just a synthetic one. The class is tagged
 * {@code slow}: it is the one ledger integration test whose runtime is dominated by bulk setup
 * rather than by the behaviour under test.
 */
@Tag("slow")
class PointInTimePerformanceIT extends PostgresIT {

    private static final int POSTINGS = 100_000;
    private static final long BUDGET_MILLIS = 150;
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
    private static final CurrencyCode CAD = CurrencyCode.CAD;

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

    @Test
    void balancesAsOfStaysUnderTheBudgetWithOneHundredThousandPostings() {
        MerchantId merchant = ids.merchantId();
        jdbc.update("INSERT INTO merchants (id, name) VALUES (?, ?)", merchant.value(), "point in time performance");
        JooqLedgerService ledger = new JooqLedgerService(dsl, writer, Clock.systemUTC(), retryPolicy,
                transactions, ids, metrics, strategy).forMerchant(merchant);
        Account account = ledger.createAccount(new NewAccount("hot", AccountType.ASSET, CAD, "hot account"));
        Account contra = ledger.createAccount(new NewAccount("hot_contra", AccountType.EQUITY, CAD, "contra"));
        bulkInsert(merchant, account.id().value(), contra.id().value());

        Instant asOf = BASE.plusNanos(POSTINGS / 2L * 1000L);
        for (int i = 0; i < 3; i++) {
            ledger.balancesAsOf(account.id(), asOf);
        }
        long bestNanos = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            long start = System.nanoTime();
            ledger.balancesAsOf(account.id(), asOf);
            bestNanos = Math.min(bestNanos, System.nanoTime() - start);
        }

        System.out.printf("POINT-IN-TIME: balancesAsOf over %d postings took %d ms (budget %d ms)%n",
                POSTINGS, bestNanos / 1_000_000, BUDGET_MILLIS);
        assertTrue(bestNanos < BUDGET_MILLIS * 1_000_000L,
                "balancesAsOf took " + bestNanos / 1_000_000 + " ms, budget " + BUDGET_MILLIS + " ms");
    }

    private void bulkInsert(MerchantId merchant, String accountId, String contraId) {
        transactions.inTransaction(() -> {
            jdbc.execute("""
                    insert into journal_entries (id, merchant_id, type, description, effective_at, created_at)
                    select 'je_' || lpad(i::text, 26, '0'), %s, 'TRANSFER', 'performance fixture',
                           timestamptz '2026-01-01T00:00:00+00' + (i || ' microseconds')::interval, now()
                    from generate_series(1, %d) as i
                    """.formatted(quoted(merchant.value()), POSTINGS));
            jdbc.execute("""
                    insert into postings (id, entry_id, account_id, currency, layer, amount_minor,
                                          effective_at, created_at)
                    select 'je_' || lpad(i::text, 26, '0') || ':000', 'je_' || lpad(i::text, 26, '0'),
                           %s, 'CAD', 'POSTED', 1,
                           timestamptz '2026-01-01T00:00:00+00' + (i || ' microseconds')::interval, now()
                    from generate_series(1, %d) as i
                    """.formatted(quoted(accountId), POSTINGS));
            jdbc.execute("""
                    insert into postings (id, entry_id, account_id, currency, layer, amount_minor,
                                          effective_at, created_at)
                    select 'je_' || lpad(i::text, 26, '0') || ':001', 'je_' || lpad(i::text, 26, '0'),
                           %s, 'CAD', 'POSTED', -1,
                           timestamptz '2026-01-01T00:00:00+00' + (i || ' microseconds')::interval, now()
                    from generate_series(1, %d) as i
                    """.formatted(quoted(contraId), POSTINGS));
        });
    }

    private static String quoted(String value) {
        return "'" + value.replace("'", "''") + "'";
    }
}
