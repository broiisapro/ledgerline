package dev.ledgerline.api.ledger;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The shared retry policy for concurrency conflicts (FR-1.17), whichever {@link ConcurrencyStrategy}
 * runs: full-jitter exponential backoff with a base delay of 5 ms, a cap of 200 ms and at most 8
 * attempts. It retries {@link ConcurrencyConflictException} and PostgreSQL's serialization-failure
 * ({@code 40001}) and deadlock ({@code 40P01}) SQLSTATEs.
 *
 * <p>The policy is deliberately the only retry mechanism in the ledger: {@code post} uses it for a
 * standalone transaction, and the idempotency filter reuses it to retry the whole request
 * transaction. Because it retries a <em>unit of work that owns its transaction</em>, it refuses to
 * run while a transaction is already active — retrying inside a transaction it does not own would
 * re-run statements against an aborted transaction. When a caller already owns the transaction, the
 * conflict propagates and the owner decides.
 *
 * <p>Sleeping goes through an injectable {@link Sleeper} so tests never wait on real backoff.
 */
@Component
public class ConcurrencyRetryPolicy {

    /** Defaults of FR-1.17; the YAML may override them. */
    public static final int DEFAULT_BASE_DELAY_MS = 5;
    public static final int DEFAULT_MAX_DELAY_MS = 200;
    public static final int DEFAULT_MAX_ATTEMPTS = 8;

    /** The one thing that makes the backoff observable in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final int baseDelayMs;
    private final int maxDelayMs;
    private final int maxAttempts;
    private final Sleeper sleeper;
    private final Counter retries;

    @Autowired
    public ConcurrencyRetryPolicy(
            @Value("${ledgerline.ledger.retry.base-delay-ms:" + DEFAULT_BASE_DELAY_MS + "}") int baseDelayMs,
            @Value("${ledgerline.ledger.retry.max-delay-ms:" + DEFAULT_MAX_DELAY_MS + "}") int maxDelayMs,
            @Value("${ledgerline.ledger.retry.max-attempts:" + DEFAULT_MAX_ATTEMPTS + "}") int maxAttempts,
            MeterRegistry metrics) {
        this(baseDelayMs, maxDelayMs, maxAttempts, Thread::sleep, metrics);
    }

    public ConcurrencyRetryPolicy(int baseDelayMs, int maxDelayMs, int maxAttempts, Sleeper sleeper,
                                  MeterRegistry metrics) {
        if (baseDelayMs < 0) {
            throw new IllegalArgumentException("base delay can never be negative: " + baseDelayMs);
        }
        if (maxDelayMs < baseDelayMs) {
            throw new IllegalArgumentException("max delay " + maxDelayMs + " is below the base delay " + baseDelayMs);
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("max attempts must be at least 1: " + maxAttempts);
        }
        this.baseDelayMs = baseDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.maxAttempts = maxAttempts;
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        this.retries = Objects.requireNonNull(metrics, "metrics").counter("ledgerline.concurrency.retries");
    }

    /**
     * Runs {@code operation} and retries it — the whole operation, including its transaction — when
     * it fails with a retryable conflict, at most {@link #maxAttempts} attempts in total. Any other
     * failure propagates unchanged. When the attempts run out the last conflict propagates, as a
     * {@link ConcurrencyConflictException} even if PostgreSQL reported it: a serializable
     * transaction can fail on its commit, where the ledger engine no longer sees the failure.
     *
     * @throws IllegalStateException when called while a transaction is already active, because the
     *     caller would then own the transaction boundary and must retry it itself
     */
    public <T> T retry(Supplier<T> operation) {
        Objects.requireNonNull(operation, "operation");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ConcurrencyRetryPolicy retries a unit of work that owns its transaction; "
                    + "inside a caller's transaction the conflict propagates and the owner retries");
        }
        int attempt = 1;
        while (true) {
            try {
                return operation.get();
            } catch (RuntimeException failure) {
                if (!isRetryable(failure)) {
                    throw failure;
                }
                if (attempt >= maxAttempts) {
                    throw asConflict(failure);
                }
                retries.increment();
                sleepFullJitter(attempt);
                attempt++;
            }
        }
    }

    /** True for the failures FR-1.17 retries: our own conflict marker, {@code 40001} and {@code 40P01}. */
    public static boolean isRetryable(Throwable failure) {
        if (failure instanceof ConcurrencyConflictException) {
            return true;
        }
        return SqlStates.sqlStateOf(failure)
                .filter(state -> SqlStates.SERIALIZATION_FAILURE.equals(state) || SqlStates.DEADLOCK_DETECTED.equals(state))
                .isPresent();
    }

    /** The failure as our own conflict exception when it is one, otherwise the failure itself. */
    static RuntimeException asConflict(RuntimeException failure) {
        if (failure instanceof ConcurrencyConflictException || !isRetryable(failure)) {
            return failure;
        }
        return new ConcurrencyConflictException("PostgreSQL cancelled the transaction because of a concurrent one "
                + "(SQLSTATE " + SqlStates.sqlStateOfOrUnknown(failure) + "); it must be retried", failure);
    }

    /**
     * Full jitter (AWS-style): sleep a uniformly random duration in {@code [0, min(cap, base * 2^(attempt-1))]}.
     * Jitter decorrelates the retrying writers, which is what stops a hot account from producing
     * synchronized retry storms.
     */
    private void sleepFullJitter(int attempt) {
        int shift = Math.min(attempt - 1, 30);
        long ceiling = Math.min((long) maxDelayMs, (long) baseDelayMs << shift);
        long delay = ThreadLocalRandom.current().nextLong(ceiling + 1);
        try {
            sleeper.sleep(delay);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ConcurrencyConflictException("interrupted while retrying a concurrency conflict", interrupted);
        }
    }
}
