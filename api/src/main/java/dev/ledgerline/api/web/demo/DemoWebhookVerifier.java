package dev.ledgerline.api.web.demo;

import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;

import dev.ledgerline.api.webhooks.WebhookSecretCipher;
import dev.ledgerline.api.webhooks.WebhookSigner;
import java.util.List;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verifies the Standard Webhooks signature of a delivery the embedded demo sink received (issue
 * #158, FR-1.20). The {@code webhook-id} header is the outbox event id; the delivery row the relay
 * created names the endpoint that sent the delivery, and that endpoint's {@code secret_enc} is the
 * one encrypted copy every merchant endpoint keeps. The ciphertext is decrypted for the check and
 * discarded: the demo never stores a plaintext secret or a second copy of it.
 *
 * <p>The tolerance and the clock are the signer's own, so the check runs on the demo clock: the
 * seeded stack moves the API's simulated time about a month ahead, and a verifier reading the wall
 * clock would reject every delivery.
 */
final class DemoWebhookVerifier {

    private static final Logger LOG = LoggerFactory.getLogger(DemoWebhookVerifier.class);

    private final DSLContext dsl;
    private final WebhookSecretCipher cipher;
    private final WebhookSigner signer;

    DemoWebhookVerifier(DSLContext dsl, WebhookSecretCipher cipher, WebhookSigner signer) {
        this.dsl = dsl;
        this.cipher = cipher;
        this.signer = signer;
    }

    /** Whether the delivery named by {@code webhookId} carries a valid signature of {@code body}. */
    boolean verify(String webhookId, String timestamp, String signature, byte[] body) {
        if (isBlank(webhookId) || isBlank(timestamp) || isBlank(signature)) {
            return false;
        }
        long unixTime;
        try {
            unixTime = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException notEpochSeconds) {
            return false;
        }
        byte[] secret = secretFor(webhookId);
        if (secret == null) {
            return false;
        }
        return signer.verify(webhookId, unixTime, body, signature, List.of(secret));
    }

    /**
     * The signing secret of the demo endpoint behind this event, or {@code null} when the id names
     * no delivery to the embedded sink (a hand-made POST, or a delivery to the compose sink).
     */
    private byte[] secretFor(String webhookId) {
        try {
            Record row = dsl.select(WEBHOOK_ENDPOINTS.SECRET_ENC)
                    .from(WEBHOOK_DELIVERIES)
                    .join(WEBHOOK_ENDPOINTS).on(WEBHOOK_ENDPOINTS.ID.eq(WEBHOOK_DELIVERIES.ENDPOINT_ID))
                    .where(WEBHOOK_DELIVERIES.EVENT_ID.eq(webhookId)
                            .and(DSL.lower(WEBHOOK_ENDPOINTS.URL).like("%" + DemoPublicBaseUrl.SINK_PATH)))
                    .orderBy(WEBHOOK_DELIVERIES.CREATED_AT.desc())
                    .limit(1)
                    .fetchOne();
            return row == null ? null : cipher.decrypt(row.get(WEBHOOK_ENDPOINTS.SECRET_ENC));
        } catch (RuntimeException failure) {
            // a sink is demo tooling: an unreadable secret marks the delivery unverified instead of
            // failing the sender's POST and turning a delivery into a retry loop
            LOG.warn("the embedded demo sink could not verify delivery {}: {}", webhookId,
                    failure.getMessage());
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
