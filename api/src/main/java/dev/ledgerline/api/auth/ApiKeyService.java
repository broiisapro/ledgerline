package dev.ledgerline.api.auth;

import static dev.ledgerline.db.jooq.Tables.API_KEYS;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.versioning.ApiVersion;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jooq.DSLContext;
import org.jooq.Record3;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Mints and verifies merchant API keys (FR-1.22).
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
 */
@Component
public class ApiKeyService {

    /** The documented key shape: the contract's bearer scheme and the only keys this service mints. */
    public static final String KEY_PREFIX = "sk_test_";

    private static final int SECRET_LENGTH = 32;
    private static final int DISPLAY_PREFIX_LENGTH = 12;
    private static final char[] BASE62 =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final byte[] pepper;

    public ApiKeyService(DSLContext dsl, IdGenerator ids, Clock clock,
            @Value("${ledgerline.auth.api-key-pepper}") String pepper) {
        this.dsl = dsl;
        this.ids = ids;
        this.clock = clock;
        this.pepper = pepper.getBytes(StandardCharsets.UTF_8);
        if (pepper.isBlank()) {
            throw new IllegalStateException("ledgerline.auth.api-key-pepper must not be blank");
        }
    }

    /**
     * Mints a key for the merchant, pinned to {@link ApiVersion#LATEST} (decision K9), and returns
     * the only copy of the secret. The caller (issue #20's {@code POST /v1/api_keys}, or
     * {@code AuthTestSupport}) must hand it to the client before it is lost.
     */
    public IssuedApiKey issue(MerchantId merchant) {
        String secret = KEY_PREFIX + randomBase62();
        String id = ids.next("key");
        String displayPrefix = secret.substring(0, DISPLAY_PREFIX_LENGTH);

        dsl.insertInto(API_KEYS)
                .columns(API_KEYS.ID, API_KEYS.MERCHANT_ID, API_KEYS.KEY_HASH, API_KEYS.DISPLAY_PREFIX,
                        API_KEYS.API_VERSION, API_KEYS.CREATED_AT)
                .values(id, merchant.value(), hash(secret), displayPrefix, ApiVersion.LATEST.value(),
                        OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .execute();

        return new IssuedApiKey(id, secret, displayPrefix, ApiVersion.LATEST);
    }

    /**
     * Verifies a presented secret and records the use. An unknown, malformed or revoked key is
     * empty, which the caller turns into the same {@code 401 unauthenticated} response as a missing
     * one, so a probe cannot tell the cases apart.
     */
    public Optional<MerchantPrincipal> authenticate(String presentedSecret) {
        if (presentedSecret == null || !presentedSecret.startsWith(KEY_PREFIX)) {
            return Optional.empty();
        }

        Record3<String, String, String> key = dsl
                .select(API_KEYS.ID, API_KEYS.MERCHANT_ID, API_KEYS.API_VERSION)
                .from(API_KEYS)
                .where(API_KEYS.KEY_HASH.eq(hash(presentedSecret)))
                .and(API_KEYS.REVOKED_AT.isNull())
                .fetchOne();
        if (key == null) {
            return Optional.empty();
        }

        dsl.update(API_KEYS)
                .set(API_KEYS.LAST_USED_AT, OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .where(API_KEYS.ID.eq(key.value1()))
                .execute();

        ApiVersion pinned = ApiVersion.parse(key.value3()).orElse(ApiVersion.DEFAULT);
        return Optional.of(new MerchantPrincipal(MerchantId.of(key.value2()), pinned));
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

    private String randomBase62() {
        StringBuilder secret = new StringBuilder(SECRET_LENGTH);
        for (int i = 0; i < SECRET_LENGTH; i++) {
            secret.append(BASE62[random.nextInt(BASE62.length)]);
        }
        return secret.toString();
    }
}
