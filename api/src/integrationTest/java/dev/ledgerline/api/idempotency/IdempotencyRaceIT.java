package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.ledger.MerchantLedgers;
import dev.ledgerline.api.support.AuthTestSupport;
import dev.ledgerline.core.Account;
import dev.ledgerline.core.AccountType;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.core.NewAccount;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * FR-1.18's classic race: one hundred concurrent identical requests under one key must produce
 * exactly one effect, and every answer must be either the one success body or
 * {@code 409 idempotency_request_in_progress}. It drives the real
 * {@code POST /v1/ledger/transfers} endpoint (the Wave 1 test-only effect endpoint is gone).
 *
 * <p>The overlap is made deterministic instead of lucky: the test holds a row lock on the source
 * account's {@code account_balances} row, so the request that wins the claim blocks inside its
 * business transaction after the claim, and the losers must collide with an in-progress key while
 * it waits. Replacing the atomic claim with a read-then-insert turns those losers into duplicate
 * key failures (the classic bug this test exists to catch).
 *
 * <p>Real HTTP on a random port (decision G8), because the filter's conflict retry re-dispatches
 * through the servlet container, which a mock chain cannot do.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // the base class's properties, repeated because this annotation replaces it
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false"
})
class IdempotencyRaceIT extends PostgresIT {

    private static final int REQUESTS = 100;

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MerchantLedgers ledgers;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void hundredConcurrentSameKeyPostsExactlyOnce() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        LedgerService ledger = ledgers.forMerchant(merchant.merchantId());
        // an overdraft limit wide enough that the transfer's funds guard cannot reject it: this test
        // races the claim, not the guard
        Account from = ledger.createAccount(new NewAccount("race_from", AccountType.ASSET, CurrencyCode.CAD,
                "race source", 1_000_000L, Map.of()));
        Account to = ledger.createAccount(new NewAccount("race_to", AccountType.ASSET, CurrencyCode.CAD,
                "race target", 1_000_000L, Map.of()));
        String body = "{\"from_account\":\"%s\",\"to_account\":\"%s\",\"amount_minor\":1234,\"currency\":\"CAD\"}"
                .formatted(from.id().value(), to.id().value());
        String key = "race-" + UUID.randomUUID();

        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try (Connection lock = dataSource.getConnection()) {
            lock.setAutoCommit(false);
            try (PreparedStatement statement = lock.prepareStatement(
                    "select 1 from account_balances where account_id = ? for update")) {
                statement.setString(1, from.id().value());
                statement.executeQuery();
            }

            CountDownLatch start = new CountDownLatch(1);
            for (int i = 0; i < REQUESTS; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return post(merchant, key, body);
                }));
            }
            start.countDown();

            // the claim winner is blocked on the locked row, so any response that arrives before
            // the lock is released must be a loser's 409
            HttpResponse<String> collided = firstCompleted(futures, 30);
            assertNotNull(collided, "a loser must collide with the in-progress key while the winner is blocked");
            assertEquals(409, collided.statusCode(), collided.body());
            assertTrue(collided.body().contains("idempotency_request_in_progress"), collided.body());

            lock.rollback();
        }

        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            responses.add(future.get(60, TimeUnit.SECONDS));
        }

        assertEquals(1, transferEntries(merchant), "exactly one effect for one key");

        List<Integer> statuses = responses.stream().map(HttpResponse::statusCode).toList();
        long succeeded = statuses.stream().filter(status -> status == 201).count();
        long inProgress = statuses.stream().filter(status -> status == 409).count();
        assertEquals(REQUESTS, succeeded + inProgress, "every response is a 201 or a 409: " + statuses);
        assertTrue(succeeded >= 1, "the winner answered successfully: " + statuses);
        assertTrue(inProgress >= 1, "real overlap: losers collided while the winner was in flight: " + statuses);

        Set<String> successBodies = responses.stream()
                .filter(response -> response.statusCode() == 201)
                .map(HttpResponse::body)
                .collect(Collectors.toSet());
        assertEquals(1, successBodies.size(), "every success response is byte-identical: " + successBodies);

        long freshSuccesses = responses.stream()
                .filter(response -> response.statusCode() == 201)
                .filter(response -> response.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).isEmpty())
                .count();
        assertEquals(1, freshSuccesses, "exactly one response ran the handler; the rest are replays");
        for (HttpResponse<String> response : responses) {
            if (response.statusCode() == 409) {
                assertTrue(response.body().contains("idempotency_request_in_progress"),
                        "a 409 carries the in-progress code: " + response.body());
            }
        }

        HttpResponse<String> replayed = post(merchant, key, body);
        assertEquals(201, replayed.statusCode());
        assertEquals("true", replayed.headers().firstValue(IdempotencyFilter.REPLAYED_HEADER).orElse(null));
        assertEquals(successBodies.iterator().next(), replayed.body(), "the replay is byte-identical");
        assertEquals(1, transferEntries(merchant), "a replay must not add an effect");
    }

    @Test
    void theSameKeyWithADifferentBodyIsRejectedAndTheOriginalStillReplays() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        LedgerService ledger = ledgers.forMerchant(merchant.merchantId());
        Account from = ledger.createAccount(new NewAccount("fingerprint_from", AccountType.ASSET,
                CurrencyCode.CAD, "fingerprint source", 1_000_000L, Map.of()));
        Account to = ledger.createAccount(new NewAccount("fingerprint_to", AccountType.ASSET,
                CurrencyCode.CAD, "fingerprint target", 1_000_000L, Map.of()));
        String key = "fingerprint-" + UUID.randomUUID();
        String body = transferBody(from, to, 1234);
        String mutated = transferBody(from, to, 9999);

        HttpResponse<String> first = post(merchant, key, body);
        assertEquals(201, first.statusCode(), first.body());

        HttpResponse<String> mismatch = post(merchant, key, mutated);
        assertEquals(422, mismatch.statusCode());
        assertTrue(mismatch.body().contains("idempotency_key_reused"), mismatch.body());

        HttpResponse<String> replay = post(merchant, key, body);
        assertEquals(201, replay.statusCode());
        assertEquals(first.body(), replay.body());
        assertEquals(1, transferEntries(merchant));
    }

    @Test
    void aMissingOrMalformedKeyNeverReachesTheHandler() throws Exception {
        AuthTestSupport.NewMerchant merchant = AuthTestSupport.from(context).newMerchant();
        LedgerService ledger = ledgers.forMerchant(merchant.merchantId());
        Account from = ledger.createAccount(new NewAccount("missing_from", AccountType.ASSET, CurrencyCode.CAD,
                "missing source", 1_000_000L, Map.of()));
        Account to = ledger.createAccount(new NewAccount("missing_to", AccountType.ASSET, CurrencyCode.CAD,
                "missing target", 1_000_000L, Map.of()));
        String body = transferBody(from, to, 1234);

        HttpResponse<String> missing = send(merchant.authorization(), null, body);
        assertEquals(400, missing.statusCode());
        assertTrue(missing.body().contains("idempotency_key_required"), missing.body());

        HttpResponse<String> malformed = send(merchant.authorization(), "a key with spaces", body);
        assertEquals(400, malformed.statusCode());
        assertTrue(malformed.body().contains("invalid_request"), malformed.body());

        assertEquals(0, transferEntries(merchant));
    }

    private String transferBody(Account from, Account to, long amountMinor) {
        return "{\"from_account\":\"%s\",\"to_account\":\"%s\",\"amount_minor\":%d,\"currency\":\"CAD\"}"
                .formatted(from.id().value(), to.id().value(), amountMinor);
    }

    private HttpResponse<String> post(AuthTestSupport.NewMerchant merchant, String key, String content)
            throws IOException, InterruptedException {
        return send(merchant.authorization(), key, content);
    }

    private HttpResponse<String> send(String authorization, String key, String content)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/v1/ledger/transfers"))
                .header("Authorization", authorization)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(content));
        if (key != null) {
            request.header(IdempotencyFilter.KEY_HEADER, key);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The first request to complete, or null when none did within the timeout. */
    private static HttpResponse<String> firstCompleted(List<Future<HttpResponse<String>>> futures, int seconds)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            for (Future<HttpResponse<String>> future : futures) {
                if (future.isDone()) {
                    return future.get();
                }
            }
            Thread.sleep(20);
        }
        return null;
    }

    private int transferEntries(AuthTestSupport.NewMerchant merchant) {
        Integer entries = jdbc.queryForObject("select count(*) from journal_entries where merchant_id = ? "
                + "and type = 'TRANSFER'", Integer.class, merchant.merchantId().value());
        return entries == null ? 0 : entries;
    }
}
