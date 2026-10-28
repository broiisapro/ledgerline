package dev.ledgerline.api.idempotency;

import static dev.ledgerline.db.jooq.Tables.IDEMPOTENCY_KEYS;

import dev.ledgerline.api.common.MerchantId;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Postgres {@link IdempotencyStore} of FR-1.18 and decision K3.
 *
 * <p>{@link #claim} opens its own short transaction ({@code REQUIRES_NEW}) and races exactly one
 * {@code INSERT … ON CONFLICT DO NOTHING} against the unique {@code (merchant_id, key)}; whichever
 * statement loses reads the row and decides. There is no read-then-insert window to race: a lost
 * claim is either a replay of a completed response, a fingerprint mismatch, or an in-flight lease
 * that can be reclaimed once it expires (crash recovery) or once the key's 24-hour TTL passes.
 *
 * <p>{@link #complete} is {@code MANDATORY}: the stored response commits inside the caller's
 * business transaction, so a crash can never leave an effect without its response.
 */
@Component
public class PostgresIdempotencyStore implements IdempotencyStore {

    private static final String IN_PROGRESS = "in_progress";
    private static final String COMPLETED = "completed";
    private static final int RE_READ_ATTEMPTS = 3;

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final DSLContext dsl;
    private final Clock clock;
    private final Duration ttl;

    public PostgresIdempotencyStore(DSLContext dsl, Clock clock, IdempotencyProperties properties) {
        this.dsl = dsl;
        this.clock = clock;
        this.ttl = properties.ttl();
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim claim(MerchantId merchant, String key, String fingerprint, Duration lease) {
        for (int attempt = 0; attempt < RE_READ_ATTEMPTS; attempt++) {
            OffsetDateTime now = now();
            if (insertClaim(merchant, key, fingerprint, lease, now)) {
                return new Claim.New();
            }
            Record existing = read(merchant, key);
            if (existing == null) {
                // released between the insert and the read; the next attempt inserts cleanly
                continue;
            }
            if (isExpired(existing, now)) {
                if (reclaimExpired(merchant, key, fingerprint, lease, now)) {
                    return new Claim.New();
                }
                continue;
            }
            if (!fingerprint.equals(existing.get(IDEMPOTENCY_KEYS.FINGERPRINT))) {
                return new Claim.Mismatch();
            }
            if (COMPLETED.equals(existing.get(IDEMPOTENCY_KEYS.STATE))) {
                return new Claim.Replay(storedResponse(existing));
            }
            if (IN_PROGRESS.equals(existing.get(IDEMPOTENCY_KEYS.STATE))) {
                if (hasActiveLease(existing, now)) {
                    return new Claim.InProgress();
                }
                if (renewLease(merchant, key, lease, now)) {
                    return new Claim.New();
                }
                // another request reclaimed the expired lease first; read the row again
                continue;
            }
            throw new IllegalStateException(
                    "idempotency key is in an unknown state: " + existing.get(IDEMPOTENCY_KEYS.STATE));
        }
        return new Claim.InProgress();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(MerchantId merchant, String key, StoredResponse response) {
        int updated = dsl.update(IDEMPOTENCY_KEYS)
                .set(IDEMPOTENCY_KEYS.STATE, COMPLETED)
                .set(IDEMPOTENCY_KEYS.RESPONSE_STATUS, response.status())
                .set(IDEMPOTENCY_KEYS.RESPONSE_HEADERS, JSONB.valueOf(writeHeaders(response.headers())))
                .set(IDEMPOTENCY_KEYS.RESPONSE_BODY, response.body())
                .set(IDEMPOTENCY_KEYS.COMPLETED_AT, now())
                .set(IDEMPOTENCY_KEYS.LOCKED_UNTIL, (OffsetDateTime) null)
                .where(IDEMPOTENCY_KEYS.MERCHANT_ID.eq(merchant.value())
                        .and(IDEMPOTENCY_KEYS.KEY.eq(key))
                        .and(IDEMPOTENCY_KEYS.STATE.eq(IN_PROGRESS)))
                .execute();
        if (updated != 1) {
            throw new IllegalStateException("there is no in-progress idempotency claim to complete; "
                    + "the key was released or already completed");
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void release(MerchantId merchant, String key) {
        dsl.update(IDEMPOTENCY_KEYS)
                .set(IDEMPOTENCY_KEYS.LOCKED_UNTIL, (OffsetDateTime) null)
                .where(IDEMPOTENCY_KEYS.MERCHANT_ID.eq(merchant.value())
                        .and(IDEMPOTENCY_KEYS.KEY.eq(key))
                        .and(IDEMPOTENCY_KEYS.STATE.eq(IN_PROGRESS)))
                .execute();
    }

    private boolean insertClaim(MerchantId merchant, String key, String fingerprint, Duration lease,
            OffsetDateTime now) {
        return dsl.insertInto(IDEMPOTENCY_KEYS)
                .columns(IDEMPOTENCY_KEYS.MERCHANT_ID, IDEMPOTENCY_KEYS.KEY, IDEMPOTENCY_KEYS.FINGERPRINT,
                        IDEMPOTENCY_KEYS.STATE, IDEMPOTENCY_KEYS.LOCKED_UNTIL, IDEMPOTENCY_KEYS.EXPIRES_AT)
                .values(merchant.value(), key, fingerprint, IN_PROGRESS, now.plus(lease), now.plus(ttl))
                .onConflictDoNothing()
                .returning(IDEMPOTENCY_KEYS.MERCHANT_ID)
                .fetchOne() != null;
    }

    private boolean reclaimExpired(MerchantId merchant, String key, String fingerprint, Duration lease,
            OffsetDateTime now) {
        return dsl.update(IDEMPOTENCY_KEYS)
                .set(IDEMPOTENCY_KEYS.FINGERPRINT, fingerprint)
                .set(IDEMPOTENCY_KEYS.STATE, IN_PROGRESS)
                .set(IDEMPOTENCY_KEYS.RESPONSE_STATUS, (Integer) null)
                .set(IDEMPOTENCY_KEYS.RESPONSE_HEADERS, (JSONB) null)
                .set(IDEMPOTENCY_KEYS.RESPONSE_BODY, (byte[]) null)
                .set(IDEMPOTENCY_KEYS.COMPLETED_AT, (OffsetDateTime) null)
                .set(IDEMPOTENCY_KEYS.LOCKED_UNTIL, now.plus(lease))
                .set(IDEMPOTENCY_KEYS.EXPIRES_AT, now.plus(ttl))
                .where(IDEMPOTENCY_KEYS.MERCHANT_ID.eq(merchant.value())
                        .and(IDEMPOTENCY_KEYS.KEY.eq(key))
                        .and(IDEMPOTENCY_KEYS.EXPIRES_AT.le(now)))
                .execute() == 1;
    }

    private boolean renewLease(MerchantId merchant, String key, Duration lease, OffsetDateTime now) {
        return dsl.update(IDEMPOTENCY_KEYS)
                .set(IDEMPOTENCY_KEYS.LOCKED_UNTIL, now.plus(lease))
                .where(IDEMPOTENCY_KEYS.MERCHANT_ID.eq(merchant.value())
                        .and(IDEMPOTENCY_KEYS.KEY.eq(key))
                        .and(IDEMPOTENCY_KEYS.STATE.eq(IN_PROGRESS))
                        .and(IDEMPOTENCY_KEYS.LOCKED_UNTIL.isNull()
                                .or(IDEMPOTENCY_KEYS.LOCKED_UNTIL.le(now))))
                .execute() == 1;
    }

    private Record read(MerchantId merchant, String key) {
        return dsl.selectFrom(IDEMPOTENCY_KEYS)
                .where(IDEMPOTENCY_KEYS.MERCHANT_ID.eq(merchant.value())
                        .and(IDEMPOTENCY_KEYS.KEY.eq(key)))
                .fetchOne();
    }

    private static boolean isExpired(Record row, OffsetDateTime now) {
        return !row.get(IDEMPOTENCY_KEYS.EXPIRES_AT).isAfter(now);
    }

    private static boolean hasActiveLease(Record row, OffsetDateTime now) {
        OffsetDateTime lockedUntil = row.get(IDEMPOTENCY_KEYS.LOCKED_UNTIL);
        return lockedUntil != null && lockedUntil.isAfter(now);
    }

    private static StoredResponse storedResponse(Record row) {
        Integer status = row.get(IDEMPOTENCY_KEYS.RESPONSE_STATUS);
        if (status == null) {
            throw new IllegalStateException("a completed idempotency key has no stored status");
        }
        byte[] body = row.get(IDEMPOTENCY_KEYS.RESPONSE_BODY);
        return new StoredResponse(status, readHeaders(row.get(IDEMPOTENCY_KEYS.RESPONSE_HEADERS)),
                body == null ? new byte[0] : body);
    }

    private static Map<String, List<String>> readHeaders(JSONB stored) {
        if (stored == null) {
            return Map.of();
        }
        return JSON.readValue(stored.data(), new TypeReference<Map<String, List<String>>>() {
        });
    }

    private static String writeHeaders(Map<String, List<String>> headers) {
        return JSON.writeValueAsString(headers);
    }

    private OffsetDateTime now() {
        // The columns keep microseconds, so the instant the lease and TTL predicates compare against
        // must as well: a nanosecond tail is rounded away on write, and comparing a rounded column
        // with an unrounded clock value would make a row look a fraction of a microsecond younger
        // than it is (decision K56).
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }
}
