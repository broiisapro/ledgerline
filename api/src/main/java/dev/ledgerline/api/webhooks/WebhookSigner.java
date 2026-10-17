package dev.ledgerline.api.webhooks;

import java.util.List;

/**
 * Signs and verifies webhook deliveries with the Standard Webhooks scheme (FR-1.20). Frozen for
 * Phase 1.
 *
 * <p>The signature header is {@code v1,<base64(HMAC-SHA256(secret, "{msgId}.{timestamp}.{body}"))>},
 * space-delimited when several secrets are active during a rotation. Verification compares in
 * constant time ({@link java.security.MessageDigest#isEqual}) and enforces the five-minute
 * timestamp tolerance.
 */
public interface WebhookSigner {

    /** Signs a delivery, once per secret, newest first. */
    String sign(String msgId, long timestamp, byte[] body, List<byte[]> secrets);

    /** Verifies a {@code webhook-signature} header value against the endpoint's secrets. */
    boolean verify(String msgId, long timestamp, byte[] body, String signatureHeader, List<byte[]> secrets);
}
