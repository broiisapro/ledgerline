package dev.ledgerline.api.auth;

import static dev.ledgerline.db.jooq.Tables.API_KEY_RATE_BUCKETS;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record3;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The buckets in {@code api_key_rate_buckets}. The row lock makes instances take turns, and read
 * committed lets the one that waited see what the other left. The transaction is always its own:
 * taken tokens stay taken, whatever happens to the request.
 */
@Component
class PostgresRateLimitBuckets implements RateLimitBuckets {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, TokenBucket.Lease>> LEASES = new TypeReference<>() {
    };

    private final DSLContext dsl;

    PostgresRateLimitBuckets(DSLContext dsl) {
        this.dsl = dsl;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public TokenBucket.Taken take(String keyId, String instance, Instant releasedAt, RateLimit limit, Instant now,
            Duration leaseTime) {
        TokenBucket bucket = lock(keyId);
        if (bucket == null) {
            // two instances may both see a new key first; the row of one wins and both go on with it
            dsl.insertInto(API_KEY_RATE_BUCKETS)
                    .columns(API_KEY_RATE_BUCKETS.KEY_ID, API_KEY_RATE_BUCKETS.TOKENS_MICRO,
                            API_KEY_RATE_BUCKETS.REFILLED_AT)
                    .values(keyId, limit.burstMicro(), offsetDateTime(now))
                    .onConflictDoNothing()
                    .execute();
            bucket = lock(keyId);
        }
        TokenBucket.Taken taken = bucket.take(instance, releasedAt, limit, now, leaseTime);
        if (taken.changed()) {
            dsl.update(API_KEY_RATE_BUCKETS)
                    .set(API_KEY_RATE_BUCKETS.TOKENS_MICRO, taken.bucket().tokensMicro())
                    .set(API_KEY_RATE_BUCKETS.REFILLED_AT, offsetDateTime(taken.bucket().refilledAt()))
                    .set(API_KEY_RATE_BUCKETS.LEASES, JSONB.valueOf(JSON.writeValueAsString(taken.bucket().leases())))
                    .where(API_KEY_RATE_BUCKETS.KEY_ID.eq(keyId))
                    .execute();
        }
        return taken;
    }

    private TokenBucket lock(String keyId) {
        Record3<Long, OffsetDateTime, JSONB> row = dsl
                .select(API_KEY_RATE_BUCKETS.TOKENS_MICRO, API_KEY_RATE_BUCKETS.REFILLED_AT,
                        API_KEY_RATE_BUCKETS.LEASES)
                .from(API_KEY_RATE_BUCKETS)
                .where(API_KEY_RATE_BUCKETS.KEY_ID.eq(keyId))
                .forUpdate()
                .fetchOne();
        return row == null ? null : new TokenBucket(row.value1(), row.value2().toInstant(),
                JSON.readValue(row.value3().data(), LEASES));
    }

    private static OffsetDateTime offsetDateTime(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
