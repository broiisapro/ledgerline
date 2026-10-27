package dev.ledgerline.api.auth;

import java.time.OffsetDateTime;

/**
 * The one write authentication performs: {@code last_used_at} on a key row (issue #185).
 *
 * <p>It is an interface so {@link ApiKeyUsageRecorder} can be tested without a database, and the
 * transactional implementation is a bean of its own so the transaction starts only after the
 * recorder's gate has decided that this request is the minute's one write. Implementations must run
 * the write in their own transaction: a bookkeeping update may never join, and then roll back, a
 * request's business transaction.
 */
@FunctionalInterface
public interface ApiKeyLastUsedWriter {

    /** Sets the key's {@code last_used_at} to {@code usedAt}. */
    void record(String keyId, OffsetDateTime usedAt);
}
