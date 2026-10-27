package dev.ledgerline.api.auth;

import static dev.ledgerline.db.jooq.Tables.API_KEYS;

import java.time.OffsetDateTime;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The Postgres {@link ApiKeyLastUsedWriter}: one {@code UPDATE api_keys SET last_used_at}.
 *
 * <p>{@code REQUIRES_NEW} is deliberate. The write is bookkeeping, not business state, so it must
 * commit (or fail) on its own: it can never join a request's business transaction, hold its
 * connection past the request's commit, or mark that transaction rollback-only. Because this is its
 * own bean, the call crosses a proxy — a method on {@link ApiKeyUsageRecorder} itself would bypass
 * the transaction advice.
 */
@Component
class PostgresApiKeyLastUsedWriter implements ApiKeyLastUsedWriter {

    private final DSLContext dsl;

    PostgresApiKeyLastUsedWriter(DSLContext dsl) {
        this.dsl = dsl;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String keyId, OffsetDateTime usedAt) {
        dsl.update(API_KEYS)
                .set(API_KEYS.LAST_USED_AT, usedAt)
                .where(API_KEYS.ID.eq(keyId))
                .execute();
    }
}
