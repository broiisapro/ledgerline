package dev.ledgerline.api.idempotency;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;

/**
 * Every branch of {@link PostgresIdempotencyStore#claim} against real PostgreSQL: new, replay,
 * mismatch, in-progress, crash-recovery after the lease expires, reuse after the 24-hour TTL and
 * release. Lease and TTL expiry use {@link MutableClock}; no test sleeps.
 */
class PostgresIdempotencyStoreIT extends PostgresIT {

    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final byte[] BODY = "{\"amount_minor\":10000}".getBytes(StandardCharsets.UTF_8);

    @TestConfiguration(proxyBeanMethods = false)
    static class MutableClockConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-10-17T12:00:00Z"), ZoneOffset.UTC);
        }
    }

    @Autowired
    private IdempotencyStore store;

    @Autowired
    private MutableClock clock;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private JdbcTemplate jdbc;

    private MerchantId merchant;

    @BeforeEach
    void createMerchant() {
        merchant = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", merchant.value(), "idempotency-it");
    }

    @Test
    void aFreshKeyIsClaimedAndRunsTheRequest() {
        assertInstanceOf(Claim.New.class, store.claim(merchant, key(), fingerprint("a"), LEASE));
    }

    @Test
    void aSecondClaimWhileTheLeaseIsActiveIsInProgress() {
        String key = key();
        store.claim(merchant, key, fingerprint("a"), LEASE);

        assertInstanceOf(Claim.InProgress.class, store.claim(merchant, key, fingerprint("a"), LEASE));
    }

    @Test
    void aDifferentFingerprintIsAMismatchEvenWhileInProgress() {
        String key = key();
        store.claim(merchant, key, fingerprint("a"), LEASE);

        assertInstanceOf(Claim.Mismatch.class, store.claim(merchant, key, fingerprint("different"), LEASE));
    }

    @Test
    void aCompletedKeyReplaysTheExactStoredResponse() {
        String key = key();
        StoredResponse response = new StoredResponse(201, Map.of(
                "Content-Type", List.of("application/json"),
                "Location", List.of("/v1/payment_intents/pi_x")),
                BODY);
        store.claim(merchant, key, fingerprint("a"), LEASE);
        transactions.inTransaction(() -> store.complete(merchant, key, response));

        Claim.Replay replay = assertInstanceOf(Claim.Replay.class,
                store.claim(merchant, key, fingerprint("a"), LEASE));

        assertEquals(201, replay.response().status());
        assertEquals(response.headers(), replay.response().headers());
        assertArrayEquals(BODY, replay.response().body());
    }

    @Test
    void completeJoinsTheCallersTransaction() {
        String key = key();
        store.claim(merchant, key, fingerprint("a"), LEASE);

        assertThrows(IllegalStateException.class, () -> transactions.inTransaction(() -> {
            store.complete(merchant, key, new StoredResponse(200, Map.of(), BODY));
            throw new IllegalStateException("roll the business transaction back");
        }));

        // the response was never stored, so the claim is still in progress and replayable later
        assertInstanceOf(Claim.InProgress.class, store.claim(merchant, key, fingerprint("a"), LEASE));

        transactions.inTransaction(() -> store.complete(merchant, key, new StoredResponse(200, Map.of(), BODY)));
        assertInstanceOf(Claim.Replay.class, store.claim(merchant, key, fingerprint("a"), LEASE));
    }

    @Test
    void completeOutsideATransactionThrows() {
        String key = key();
        store.claim(merchant, key, fingerprint("a"), LEASE);

        assertThrows(IllegalTransactionStateException.class,
                () -> store.complete(merchant, key, new StoredResponse(200, Map.of(), BODY)));
    }

    @Test
    void anExpiredLeaseCanBeReclaimedAfterACrash() {
        String key = key();
        store.claim(merchant, key, fingerprint("a"), LEASE);

        clock.advance(LEASE.plusSeconds(1));
        assertInstanceOf(Claim.New.class, store.claim(merchant, key, fingerprint("a"), LEASE));
        assertInstanceOf(Claim.InProgress.class, store.claim(merchant, key, fingerprint("a"), LEASE));
    }

    @Test
    void anExpiredLeaseWithADifferentFingerprintIsStillAMismatch() {
        String key = key();
        store.claim(merchant, key, fingerprint("a"), LEASE);

        clock.advance(LEASE.plusSeconds(1));
        assertInstanceOf(Claim.Mismatch.class, store.claim(merchant, key, fingerprint("different"), LEASE));
    }

    @Test
    void aKeyExpiresAfterItsTtlAndMayBeReusedEvenAfterCompletion() {
        String key = key();
        store.claim(merchant, key, fingerprint("a"), LEASE);
        transactions.inTransaction(() ->
                store.complete(merchant, key, new StoredResponse(201, Map.of(), BODY)));

        clock.advance(IdempotencyProperties.DEFAULT_TTL.plusSeconds(1));
        assertInstanceOf(Claim.New.class, store.claim(merchant, key, fingerprint("b"), LEASE));
    }

    @Test
    void releaseMakesTheKeyClaimableAgainWithoutWaitingForTheLease() {
        String key = key();
        store.claim(merchant, key, fingerprint("a"), LEASE);

        store.release(merchant, key);

        assertInstanceOf(Claim.New.class, store.claim(merchant, key, fingerprint("a"), LEASE));
        // while the first attempt's fingerprint is retained, another body under the same key is
        // still reused-key misuse
        assertInstanceOf(Claim.Mismatch.class, store.claim(merchant, key, fingerprint("different"), LEASE));
    }

    @Test
    void keysAreScopedPerMerchant() {
        MerchantId other = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", other.value(), "idempotency-it-2");
        String key = key();

        assertInstanceOf(Claim.New.class, store.claim(merchant, key, fingerprint("a"), LEASE));
        assertInstanceOf(Claim.New.class, store.claim(other, key, fingerprint("a"), LEASE));
    }

    @Test
    void concurrentClaimsForOneKeyElectExactlyOneNewClaim() throws Exception {
        String key = key();
        String fingerprint = fingerprint("a");
        int callers = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<Claim>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return store.claim(merchant, key, fingerprint, LEASE);
                }));
            }
            start.countDown();
            List<Claim> claims = new ArrayList<>();
            for (Future<Claim> future : futures) {
                claims.add(future.get(30, TimeUnit.SECONDS));
            }

            long newClaims = claims.stream().filter(Claim.New.class::isInstance).count();
            long inProgress = claims.stream().filter(Claim.InProgress.class::isInstance).count();
            assertEquals(1, newClaims, "exactly one caller may win the claim: " + claims);
            assertEquals(callers - 1, inProgress, "every loser is in progress: " + claims);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static String key() {
        return "it-" + UUID.randomUUID();
    }

    private static String fingerprint(String seed) {
        return RequestFingerprint.of("POST", "/v1/ledger/transfers", null, seed.getBytes(StandardCharsets.UTF_8));
    }
}
