package dev.ledgerline.api.ledger;

/**
 * Raised when a ledger write lost an optimistic-concurrency race on the {@code account_balances}
 * projection: a touched account's {@code version} changed between the lock-free read and the
 * conditional update, or PostgreSQL reported a serialization failure ({@code 40001}) or a deadlock
 * ({@code 40P01}).
 *
 * <p>A standalone {@code post} retries the whole transaction internally; this exception reaches the
 * caller only after the retries are exhausted. When {@code post} runs inside a transaction it does
 * not own, it throws immediately and the transaction owner retries with the shared
 * {@link ConcurrencyRetryPolicy}. The web layer maps it to {@code 503 concurrency_conflict} with
 * {@code Retry-After: 1} (FR-1.17).
 */
public class ConcurrencyConflictException extends RuntimeException {

    public ConcurrencyConflictException(String message) {
        super(message);
    }

    public ConcurrencyConflictException(String message, Throwable cause) {
        super(message, cause);
    }
}
