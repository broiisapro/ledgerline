package dev.ledgerline.api.webhooks;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * The Standard Webhooks symmetric signer of FR-1.20.
 *
 * <p>The signed content is exactly {@code "{msgId}.{timestamp}.{body}"}, with the body's own bytes,
 * never a re-serialised copy. The signature is {@code v1,<base64(HMAC-SHA256(secret, content))>},
 * one per secret, space-delimited — newest secret first, so a rotation can publish two signatures
 * and a receiver needs either to match. Verification compares with
 * {@link MessageDigest#isEqual} (constant time) and enforces the timestamp tolerance against the
 * injected clock; every candidate signature is compared, never short-circuited on the first match.
 */
@Component
public class StandardWebhooksSigner implements WebhookSigner {

    private static final String SCHEME = "v1";

    private final Clock clock;
    private final Duration tolerance;

    public StandardWebhooksSigner(Clock clock, WebhookProperties properties) {
        this.clock = clock;
        this.tolerance = properties.tolerance();
    }

    @Override
    public String sign(String msgId, long timestamp, byte[] body, List<byte[]> secrets) {
        byte[] content = signedContent(msgId, timestamp, body);
        return secrets.stream()
                .map(secret -> SCHEME + "," + Base64.getEncoder().encodeToString(hmacSha256(secret, content)))
                .collect(Collectors.joining(" "));
    }

    @Override
    public boolean verify(String msgId, long timestamp, byte[] body, String signatureHeader,
            List<byte[]> secrets) {
        if (signatureHeader == null || signatureHeader.isBlank() || secrets.isEmpty()) {
            return false;
        }
        long skew = Math.abs(clock.instant().getEpochSecond() - timestamp);
        if (skew > tolerance.toSeconds()) {
            return false;
        }
        byte[] content = signedContent(msgId, timestamp, body);
        boolean verified = false;
        for (String candidate : signatureHeader.trim().split("\\s+")) {
            int comma = candidate.indexOf(',');
            if (comma < 0 || !SCHEME.equals(candidate.substring(0, comma))) {
                continue;
            }
            byte[] provided;
            try {
                provided = Base64.getDecoder().decode(candidate.substring(comma + 1));
            } catch (IllegalArgumentException malformed) {
                continue;
            }
            for (byte[] secret : secrets) {
                // |=, not ||: every secret is compared so the work does not depend on where a
                // match happens to be
                verified |= MessageDigest.isEqual(hmacSha256(secret, content), provided);
            }
        }
        return verified;
    }

    private static byte[] signedContent(String msgId, long timestamp, byte[] body) {
        byte[] prefix = (msgId + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] content = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, content, 0, prefix.length);
        System.arraycopy(body, 0, content, prefix.length, body.length);
        return content;
    }

    private static byte[] hmacSha256(byte[] secret, byte[] content) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(content);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HmacSHA256 is required by every JRE", impossible);
        }
    }
}
