package dev.ledgerline.api.auth;

import static dev.ledgerline.db.jooq.Tables.API_KEYS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Record4;
import org.jooq.SelectField;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Mints, verifies and manages merchant API keys.
 *
 * <p>A key is {@code sk_test_} followed by 32 base62 characters from {@link SecureRandom}. The
 * database only ever sees its HMAC-SHA256 under a server pepper plus the 12-character display
 * prefix ({@code sk_test_} + 4 characters), so a dump of {@code api_keys} cannot be turned back
 * into a working credential and the plaintext never reaches a log or a response twice. Lookup is a
 * single indexed query on the unique hash: a guess either matches a row or does not, and nothing
 * about a near miss is observable.
 *
 * <p>The pepper comes from {@code LEDGERLINE_API_KEY_PEPPER} (decision K18a); the local default is
 * for development only. Rotating the pepper invalidates every existing key, which is the point.
 *
 * <p>Authentication records {@code last_used_at} through {@link ApiKeyUsageRecorder}, which writes
 * at most once per key per minute so a busy API does not commit a bookkeeping update on every
 * request (issue #185).
 *
 * <p>{@link #list} pages by key id, which is time-ordered, so the newest key is
 * first and the cursor is just the last id of the page, made opaque.
 */
@Component
public class ApiKeyService {

    /** The documented key shape: the contract's bearer scheme and the only keys this service mints. */
    public static final String KEY_PREFIX = "sk_test_";

    static final String CURSOR_PREFIX = "cur_";
    private static final String DEFAULT_KEY_NAME = "API key";
    private static final int SECRET_LENGTH = 32;
    private static final int DISPLAY_PREFIX_LENGTH = 12;
    private static final char[] BASE62 =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final ApiKeyUsageRecorder usage;
    private final SecureRandom random = new SecureRandom();
    private final byte[] pepper;

    public ApiKeyService(DSLContext dsl, IdGenerator ids, Clock clock, ApiKeyUsageRecorder usage,
            @Value("${ledgerline.auth.api-key-pepper}") String pepper) {
        this.dsl = dsl;
        this.ids = ids;
        this.clock = clock;
        this.usage = usage;
        this.pepper = pepper.getBytes(StandardCharsets.UTF_8);
        if (pepper.isBlank()) {
            throw new IllegalStateException("ledgerline.auth.api-key-pepper must not be blank");
        }
    }

    /** Mints a key for the merchant, pinned to {@link ApiVersion#LATEST}. */
    public IssuedApiKey issue(MerchantId merchant) {
        return issue(merchant, DEFAULT_KEY_NAME);
    }

    /**
     * Mints a named key for the merchant, pinned to {@link ApiVersion#LATEST}, and
     * returns the only copy of the secret. The caller must hand it to the client before it is lost.
     */
    public IssuedApiKey issue(MerchantId merchant, String name) {
        String secret = KEY_PREFIX + randomBase62();
        String id = ids.next("key");
        String displayPrefix = secret.substring(0, DISPLAY_PREFIX_LENGTH);
        OffsetDateTime now = now();

        dsl.insertInto(API_KEYS)
                .columns(API_KEYS.ID, API_KEYS.MERCHANT_ID, API_KEYS.KEY_HASH, API_KEYS.DISPLAY_PREFIX,
                        API_KEYS.NAME, API_KEYS.API_VERSION, API_KEYS.CREATED_AT)
                .values(id, merchant.value(), hash(secret), displayPrefix, name, ApiVersion.LATEST.value(), now)
                .execute();

        return new IssuedApiKey(id, name, secret, displayPrefix, ApiVersion.LATEST, now);
    }

    /**
     * Verifies a presented secret and records the use (at most once a minute, issue #185). An
     * unknown, malformed or revoked key is empty, which the caller turns into the same {@code 401
     * unauthenticated} response as a missing one, so a probe cannot tell the cases apart.
     */
    public Optional<MerchantPrincipal> authenticate(String presentedSecret) {
        return authenticateKey(presentedSecret).map(AuthenticatedKey::principal);
    }

    /** Like {@link #authenticate}, with what the request limit needs to know about the key. */
    Optional<AuthenticatedKey> authenticateKey(String presentedSecret) {
        if (presentedSecret == null || !presentedSecret.startsWith(KEY_PREFIX)) {
            return Optional.empty();
        }

        Record4<String, String, String, Integer> key = dsl
                .select(API_KEYS.ID, API_KEYS.MERCHANT_ID, API_KEYS.API_VERSION, API_KEYS.RATE_LIMIT_PER_SECOND)
                .from(API_KEYS)
                .where(API_KEYS.KEY_HASH.eq(hash(presentedSecret)))
                .and(API_KEYS.REVOKED_AT.isNull())
                .fetchOne();
        if (key == null) {
            return Optional.empty();
        }

        usage.recordUse(key.value1());

        ApiVersion pinned = ApiVersion.parse(key.value3()).orElse(ApiVersion.DEFAULT);
        return Optional.of(new AuthenticatedKey(key.value1(),
                new MerchantPrincipal(MerchantId.of(key.value2()), pinned), key.value4()));
    }

    /** A verified key; {@code requestsPerSecond} is its own limit, or null for the default. */
    record AuthenticatedKey(String keyId, MerchantPrincipal principal, Integer requestsPerSecond) {
    }

    /** One page of the merchant's keys, newest first. {@code limit} is validated against the contract. */
    public Page<ApiKeyView> list(MerchantId merchant, String cursor, int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }

        var query = dsl.select(keyFields())
                .from(API_KEYS)
                .where(API_KEYS.MERCHANT_ID.eq(merchant.value()));
        if (cursor != null && !cursor.isBlank()) {
            query = query.and(API_KEYS.ID.lt(decodeCursor(cursor)));
        }

        List<ApiKeyView> rows = query.orderBy(API_KEYS.ID.desc()).limit(limit + 1).fetch(this::view);
        boolean more = rows.size() > limit;
        List<ApiKeyView> page = more ? List.copyOf(rows.subList(0, limit)) : rows;
        Optional<Cursor> next = more
                ? Optional.of(new Cursor(encodeCursor(page.get(page.size() - 1).id())))
                : Optional.empty();
        return new Page<>(page, next);
    }

    /**
     * Replaces the key's secret and invalidates the previous one; the response carries the new
     * secret, which is the only time it exists. A revoked key cannot be rolled.
     */
    public ApiKeyView roll(MerchantId merchant, String keyId) {
        Record key = requireKey(merchant, keyId);
        if (key.get(API_KEYS.REVOKED_AT) != null) {
            throw new InvalidStateTransitionException(
                    "API key " + keyId + " is revoked; create a new key instead of rolling it.");
        }

        String secret = KEY_PREFIX + randomBase62();
        dsl.update(API_KEYS)
                .set(API_KEYS.KEY_HASH, hash(secret))
                .set(API_KEYS.DISPLAY_PREFIX, secret.substring(0, DISPLAY_PREFIX_LENGTH))
                .set(API_KEYS.ROLLED_AT, now())
                .where(API_KEYS.ID.eq(keyId))
                .execute();

        return withSecret(requireKey(merchant, keyId), secret);
    }

    /** Revokes the key permanently; revoking an already revoked key returns it unchanged. */
    public ApiKeyView revoke(MerchantId merchant, String keyId) {
        Record key = requireKey(merchant, keyId);
        if (key.get(API_KEYS.REVOKED_AT) == null) {
            dsl.update(API_KEYS)
                    .set(API_KEYS.REVOKED_AT, now())
                    .where(API_KEYS.ID.eq(keyId))
                    .execute();
            key = requireKey(merchant, keyId);
        }
        return withSecret(key, null);
    }

    /** The key row, or {@code 404 not_found} when it is unknown or belongs to another merchant. */
    private Record requireKey(MerchantId merchant, String keyId) {
        Record key = dsl.select(keyFields()).from(API_KEYS).where(API_KEYS.ID.eq(keyId)).fetchOne();
        if (key == null) {
            throw new NotFoundException("No such API key for this merchant.");
        }
        MerchantScope.notFoundUnlessOwned(merchant, MerchantId.of(key.get(API_KEYS.MERCHANT_ID)), key);
        return key;
    }

    private static SelectField<?>[] keyFields() {
        return new SelectField<?>[] {API_KEYS.ID, API_KEYS.MERCHANT_ID, API_KEYS.NAME, API_KEYS.DISPLAY_PREFIX,
                API_KEYS.API_VERSION, API_KEYS.LAST_USED_AT, API_KEYS.CREATED_AT, API_KEYS.ROLLED_AT,
                API_KEYS.REVOKED_AT};
    }

    private ApiKeyView view(Record key) {
        return withSecret(key, null);
    }

    private static ApiKeyView withSecret(Record key, String secret) {
        return new ApiKeyView(
                key.get(API_KEYS.ID),
                key.get(API_KEYS.NAME),
                key.get(API_KEYS.DISPLAY_PREFIX),
                key.get(API_KEYS.REVOKED_AT) == null ? ApiKeyView.ACTIVE : ApiKeyView.REVOKED,
                ApiVersion.parse(key.get(API_KEYS.API_VERSION)).orElse(ApiVersion.DEFAULT),
                secret,
                key.get(API_KEYS.LAST_USED_AT),
                key.get(API_KEYS.CREATED_AT),
                key.get(API_KEYS.ROLLED_AT),
                key.get(API_KEYS.REVOKED_AT));
    }

    /** HMAC-SHA256(pepper, secret); the stored representation of a key. */
    byte[] hash(String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper, "HmacSHA256"));
            return mac.doFinal(secret.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException("HmacSHA256 is not available in this JVM", failure);
        }
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private String randomBase62() {
        StringBuilder secret = new StringBuilder(SECRET_LENGTH);
        for (int i = 0; i < SECRET_LENGTH; i++) {
            secret.append(BASE62[random.nextInt(BASE62.length)]);
        }
        return secret.toString();
    }

    static String encodeCursor(String id) {
        return CURSOR_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
    }

    static String decodeCursor(String cursor) {
        try {
            String id = new String(Base64.getUrlDecoder().decode(cursor.substring(CURSOR_PREFIX.length())),
                    StandardCharsets.UTF_8);
            if (!id.startsWith("key_")) {
                throw new IllegalArgumentException("cursor does not name a key");
            }
            return id;
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("invalid cursor");
        }
    }
}
