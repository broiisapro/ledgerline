package dev.ledgerline.api.webhooks;

import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINT_SECRETS;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

/**
 * The signing secrets that a rotation has replaced. Each one stays valid for {@link #OVERLAP}, so
 * deliveries are signed with it as well until its receiver has had time to switch.
 */
@Component
class ReplacedWebhookSecrets {

    static final Duration OVERLAP = Duration.ofHours(24);

    private final DSLContext dsl;
    private final WebhookSecretCipher cipher;

    ReplacedWebhookSecrets(DSLContext dsl, WebhookSecretCipher cipher) {
        this.dsl = dsl;
        this.cipher = cipher;
    }

    /** Keeps a replaced secret, still encrypted, and forgets the expired ones; returns its expiry. */
    OffsetDateTime keep(String endpointId, byte[] ciphertext, OffsetDateTime now) {
        dsl.deleteFrom(WEBHOOK_ENDPOINT_SECRETS)
                .where(WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID.eq(endpointId)
                        .and(WEBHOOK_ENDPOINT_SECRETS.EXPIRES_AT.le(now)))
                .execute();
        OffsetDateTime expiresAt = now.plus(OVERLAP);
        dsl.insertInto(WEBHOOK_ENDPOINT_SECRETS)
                .columns(WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID, WEBHOOK_ENDPOINT_SECRETS.SECRET_CIPHERTEXT,
                        WEBHOOK_ENDPOINT_SECRETS.CREATED_AT, WEBHOOK_ENDPOINT_SECRETS.EXPIRES_AT)
                .values(endpointId, ciphertext, now, expiresAt)
                .execute();
        return expiresAt;
    }

    /** The unexpired replaced secrets of each endpoint, newest first; endpoints without any are absent. */
    Map<String, List<byte[]>> unexpired(Collection<String> endpointIds, OffsetDateTime now) {
        if (endpointIds.isEmpty()) {
            return Map.of();
        }
        return dsl.select(WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID, WEBHOOK_ENDPOINT_SECRETS.SECRET_CIPHERTEXT)
                .from(WEBHOOK_ENDPOINT_SECRETS)
                .where(WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID.in(endpointIds)
                        .and(WEBHOOK_ENDPOINT_SECRETS.EXPIRES_AT.gt(now)))
                .orderBy(WEBHOOK_ENDPOINT_SECRETS.EXPIRES_AT.desc())
                .fetchGroups(WEBHOOK_ENDPOINT_SECRETS.ENDPOINT_ID,
                        row -> cipher.decrypt(row.get(WEBHOOK_ENDPOINT_SECRETS.SECRET_CIPHERTEXT)));
    }
}
