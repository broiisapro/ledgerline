package dev.ledgerline.api.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The retry contract of FR-1.17, without a database: what is retried, how often, with what sleeps,
 * and the rule that a caller-owned transaction is never retried from the inside.
 */
class ConcurrencyRetryPolicyTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final List<Long> sleeps = new ArrayList<>();

    private ConcurrencyRetryPolicy policy(int maxAttempts) {
        return new ConcurrencyRetryPolicy(5, 200, maxAttempts, sleeps::add, registry);
    }

    @Test
    void retriesAConflictUntilTheOperationSucceeds() {
        AtomicInteger attempts = new AtomicInteger();

        String result = policy(8).retry(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new ConcurrencyConflictException("lost the version race");
            }
            return "committed";
        });

        assertEquals("committed", result);
        assertEquals(3, attempts.get());
        assertEquals(2.0, registry.counter("ledgerline.concurrency.retries").count());
        assertEquals(2, sleeps.size(), "one backoff sleep per retry");
    }

    @Test
    void retriesSerializationFailureAndDeadlockSqlStatesDeepInTheCauseChain() {
        for (String state : List.of("40001", "40P01")) {
            AtomicInteger attempts = new AtomicInteger();

            String result = policy(3).retry(() -> {
                if (attempts.incrementAndGet() == 1) {
                    throw new RuntimeException("jooq",
                            new RuntimeException("spring", new SQLException("database", state)));
                }
                return "committed";
            });

            assertEquals("committed", result, "SQLSTATE " + state + " must be retried");
            assertEquals(2, attempts.get(), "SQLSTATE " + state + " must be retried");
        }
    }

    @Test
    void doesNotRetryFailuresThatAreNotConflicts() {
        AtomicInteger attempts = new AtomicInteger();

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> policy(8).retry(() -> {
            attempts.incrementAndGet();
            throw new IllegalArgumentException("a domain rule, not a race");
        }));

        assertEquals("a domain rule, not a race", failure.getMessage());
        assertEquals(1, attempts.get());
        assertTrue(sleeps.isEmpty());
    }

    @Test
    void givesUpAfterTheMaximumNumberOfAttempts() {
        AtomicInteger attempts = new AtomicInteger();

        ConcurrencyConflictException failure = assertThrows(ConcurrencyConflictException.class, () -> policy(4).retry(() -> {
            attempts.incrementAndGet();
            throw new ConcurrencyConflictException("still racing");
        }));

        assertEquals("still racing", failure.getMessage());
        assertEquals(4, attempts.get(), "max attempts counts the first attempt");
        assertEquals(3, sleeps.size());
        assertEquals(3.0, registry.counter("ledgerline.concurrency.retries").count());
    }

    @Test
    void aConflictPostgresReportedBecomesOurExceptionWhenTheAttemptsRunOut() {
        for (String state : List.of("40001", "40P01")) {
            RuntimeException reported = new RuntimeException("commit failed", new SQLException("database", state));
            AtomicInteger attempts = new AtomicInteger();

            ConcurrencyConflictException failure = assertThrows(ConcurrencyConflictException.class,
                    () -> policy(3).retry(() -> {
                        attempts.incrementAndGet();
                        throw reported;
                    }));

            assertEquals(3, attempts.get());
            assertEquals(reported, failure.getCause(), "the database's own error is kept");
            assertTrue(failure.getMessage().contains(state), failure.getMessage());
        }
    }

    @Test
    void fullJitterNeverExceedsTheCappedExponentialBackoff() {
        assertThrows(ConcurrencyConflictException.class, () -> policy(5).retry(() -> {
            throw new ConcurrencyConflictException("always");
        }));

        assertEquals(4, sleeps.size());
        for (int attempt = 1; attempt <= 4; attempt++) {
            long ceiling = Math.min(200L, 5L << (attempt - 1));
            long sleep = sleeps.get(attempt - 1);
            assertTrue(sleep >= 0 && sleep <= ceiling,
                    "sleep " + sleep + " for attempt " + attempt + " must be within [0, " + ceiling + "]");
        }
    }

    @Test
    void refusesToRetryInsideACallersTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class, () -> policy(8).retry(() -> "never runs"));
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
}
