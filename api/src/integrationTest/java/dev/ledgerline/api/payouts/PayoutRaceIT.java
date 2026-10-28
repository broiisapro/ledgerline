package dev.ledgerline.api.payouts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.ledger.LedgerAccounts;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.ledger.ProjectionConsistency;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.EntryRequest;
import dev.ledgerline.core.EntryType;
import dev.ledgerline.core.Layer;
import dev.ledgerline.core.NewAccount;
import dev.ledgerline.core.PostingRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * FR-1.16's classic race (issue #92): two concurrent payout runs for the same merchant and currency
 * must produce exactly one payout and exactly one hold. The Postgres advisory lock per (merchant,
 * currency) serializes the check-compute-hold-insert sequence, the transaction retry re-runs the
 * duplicate check when a projection row was changed under it, and the unique
 * {@code (merchant_id, currency, payout_date)} index is the database-level backstop.
 *
 * <p>Real HTTP on a random port (decision G8), so the two requests overlap in the servlet container
 * the way two callers would, and a table lock makes the overlap deterministic rather than lucky
 * (decision K54): both runs have passed the day's duplicate check before either may insert. With
 * the check removed the second run reaches the unique index and answers 500, which the test catches
 * on every run instead of only when the scheduler happened to interleave the two HTTP calls.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // the base class's properties, repeated because this annotation replaces it
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false",
        // this test holds a table lock on payouts while two runs queue at the insert; a background
        // feed poll that happens to apply a payout event would join that queue and muddy the wait
        "ledgerline.processor.events.enabled=false",
        // this context is cached for the rest of the JVM (decision K28): keep its pool small
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.minimum-idle=1",
})
class PayoutRaceIT extends PostgresIT {

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private LedgerAccounts accounts;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private java.time.Clock clock;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private AuthTestSupport.NewMerchant merchant;

    @BeforeEach
    void provisionMerchant() {
        merchant = AuthTestSupport.from(context).newMerchant();
        Account source = accounts.findByCode(merchant.merchantId(), "reserve", CurrencyCode.CAD)
                .orElseGet(() -> ledgers.forMerchant(merchant.merchantId()).createAccount(new NewAccount(
                        "reserve", AccountType.ASSET, CurrencyCode.CAD, "reserve")));
        Account balance = accounts.findByCode(merchant.merchantId(), Payouts.MERCHANT_BALANCE_CODE, CurrencyCode.CAD)
                .orElseThrow();
        assertTrue(ledgers.forMerchant(merchant.merchantId()).post(new EntryRequest(EntryType.OPENING, "fund",
                        List.of(new PostingRequest(source.id(), 125_000, CurrencyCode.CAD, Layer.POSTED),
                                new PostingRequest(balance.id(), -125_000, CurrencyCode.CAD, Layer.POSTED))))
                        instanceof dev.ledgerline.core.PostResult.Posted,
                "test funding must post");
    }

    @Test
    void twoConcurrentRunsProduceExactlyOnePayoutAndOneHold() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection blocker = dataSource.getConnection()) {
            // Force the dangerous interleaving: both runs must pass the "no payout today" check
            // before either inserts. A SHARE ROW EXCLUSIVE lock on payouts blocks the INSERT (which
            // takes ROW EXCLUSIVE) but not the check's plain SELECT, so with the advisory lock in
            // place one run waits at the insert and the other on the advisory lock; without it both
            // queue at (or behind) the insert. Either way both have read the day's payouts before
            // the test releases them, which is the interleaving FR-1.16 is about.
            blocker.setAutoCommit(false);
            try (Statement statement = blocker.createStatement()) {
                statement.execute("lock table payouts in share row exclusive mode");
            }

            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                start.await();
                return post("{\"currency\":\"CAD\",\"amount_minor\":1000}");
            }));
            futures.add(pool.submit(() -> {
                start.await();
                return post("{\"currency\":\"CAD\",\"amount_minor\":2000}");
            }));
            start.countDown();

            awaitBothRunsBlocked(blocker);
            blocker.rollback();

            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }

            List<Integer> statuses = responses.stream().map(HttpResponse::statusCode).toList();
            long created = statuses.stream().filter(status -> status == 201).count();
            long rejected = statuses.stream().filter(status -> status == 422).count();
            assertEquals(2, created + rejected, "every run is a clean 201 or 422, never a 500: " + statuses
                    + " " + responses.stream().map(HttpResponse::body).toList());
            assertEquals(1, created, "exactly one run created the payout: " + statuses);

            assertEquals(1, count("select count(*) from payouts where merchant_id = ?"),
                    "exactly one payout for the merchant, currency and day");
            assertEquals(1, count("select count(*) from holds where merchant_id = ?"),
                    "exactly one hold: the loser never leaves a phantom encumbrance");
            assertEquals(1, count("select count(*) from journal_entries where merchant_id = ? and type = 'HOLD'"),
                    "exactly one HOLD entry in the journal");

            Account balance = accounts.findByCode(merchant.merchantId(), Payouts.MERCHANT_BALANCE_CODE,
                    CurrencyCode.CAD).orElseThrow();
            assertTrue(ledgers.forMerchant(merchant.merchantId()).balances(balance.id()).available() >= 123_000,
                    "one hold of at most 2000 is encumbered, not two");
            ProjectionConsistency.assertMatches(jdbc, merchant.merchantId());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "the race threads must stop");
        }
    }

    /**
     * Waits until both payout runs are parked behind a lock: with the advisory lock in place one
     * waits on the table lock at the insert and the other on the advisory lock; without it both wait
     * at (or behind) the insert, the second on the balance row the first is about to change. Either
     * way both have read the day's payouts before the test lets them write, which is the
     * interleaving the race is about.
     */
    private static void awaitBothRunsBlocked(Connection blocker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        int waiting = 0;
        while (System.nanoTime() < deadline) {
            try (PreparedStatement statement = blocker.prepareStatement(
                    "select count(distinct pid) from pg_locks where not granted");
                    ResultSet rows = statement.executeQuery()) {
                rows.next();
                waiting = rows.getInt(1);
            }
            if (waiting >= 2) {
                return;
            }
            Thread.sleep(25);
        }
        fail("both payout runs must be waiting for a lock before the race is released; saw " + waiting
                + " waiting backends: " + diagnosticLocks(blocker));
    }

    private static String diagnosticLocks(Connection blocker) throws Exception {
        StringBuilder rows = new StringBuilder();
        try (Statement statement = blocker.createStatement();
                ResultSet result = statement.executeQuery(
                        "select pid, locktype, mode, coalesce(relation::regclass::text, '-') from pg_locks "
                                + "where not granted order by pid")) {
            while (result.next()) {
                rows.append("[pid=").append(result.getInt(1)).append(' ').append(result.getString(2))
                        .append('/').append(result.getString(3)).append(" rel=").append(result.getString(4))
                        .append(']');
            }
        }
        return rows.toString();
    }

    @Test
    void theUniqueIndexIsTheDatabaseBackstopForOnePayoutPerDay() {
        // the advisory lock prevents this race from ever reaching the insert; this asserts the
        // second layer, the unique (merchant_id, currency, payout_date) index, is really there
        java.time.LocalDate today = java.time.LocalDate.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
        insertPayout("po_exp_one", today);
        assertThrows(DataIntegrityViolationException.class, () -> insertPayout("po_exp_two", today));
        assertEquals(1, count("select count(*) from payouts where merchant_id = ?"));
    }

    private void insertPayout(String id, java.time.LocalDate payoutDate) {
        jdbc.update("insert into payouts (id, merchant_id, currency, amount_minor, payout_date, status, "
                        + "created_at, updated_at) values (?, ?, 'CAD', 100, ?, 'pending', now(), now())",
                id, merchant.merchantId().value(), java.sql.Date.valueOf(payoutDate));
    }

    @Test
    void aSecondRunAfterTheFirstIsAClean422() throws Exception {
        assertEquals(201, post("{\"currency\":\"CAD\",\"amount_minor\":1000}").statusCode());
        HttpResponse<String> second = post("{\"currency\":\"CAD\",\"amount_minor\":1000}");
        assertEquals(422, second.statusCode());
        assertTrue(second.body().contains("invalid_request"), second.body());
        assertEquals(1, count("select count(*) from payouts where merchant_id = ?"));
        assertEquals(1, count("select count(*) from holds where merchant_id = ?"));
    }

    private HttpResponse<String> post(String body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/payouts"))
                .header("Authorization", merchant.authorization())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "ik-" + UUID.randomUUID())
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private int count(String sql) {
        Integer value = jdbc.queryForObject(sql, Integer.class, merchant.merchantId().value());
        return value == null ? 0 : value;
    }
}
