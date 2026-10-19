package dev.ledgerline.api.webhooks;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Webhook configuration (FR-1.20, decision K23).
 *
 * @param tolerance the accepted clock skew of a delivery timestamp; the spec's default is 5 minutes
 * @param secretsKey base64 of the 32-byte AES-256 key that encrypts endpoint signing secrets
 * @param scheduleCompressionFactor demo/test knob dividing every retry delay; 1 keeps the schedule
 * @param dispatcher the dispatcher worker settings
 * @param allowInsecureUrls when true, {@code http://} endpoint URLs are accepted; the default is
 *     false (HTTPS only), and compose, the demo and tests turn it on for their local receivers
 */
@ConfigurationProperties(prefix = "ledgerline.webhooks")
public record WebhookProperties(Duration tolerance, String secretsKey, Double scheduleCompressionFactor,
        Dispatcher dispatcher, Boolean allowInsecureUrls) {

    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(5);
    /** Local development only; hosted runs set {@code LEDGERLINE_SECRETS_KEY}. */
    public static final String DEFAULT_SECRETS_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";

    public WebhookProperties {
        if (tolerance == null) {
            tolerance = DEFAULT_TOLERANCE;
        }
        if (tolerance.isZero() || tolerance.isNegative()) {
            throw new IllegalArgumentException("ledgerline.webhooks.tolerance must be positive");
        }
        if (secretsKey == null || secretsKey.isBlank()) {
            secretsKey = DEFAULT_SECRETS_KEY;
        }
        if (scheduleCompressionFactor == null) {
            scheduleCompressionFactor = 1.0;
        }
        if (scheduleCompressionFactor <= 0 || !Double.isFinite(scheduleCompressionFactor)) {
            throw new IllegalArgumentException("ledgerline.webhooks.schedule-compression-factor must be positive");
        }
        if (dispatcher == null) {
            dispatcher = new Dispatcher(true, 20, 1000);
        }
        if (allowInsecureUrls == null) {
            allowInsecureUrls = false;
        }
    }

    public record Dispatcher(boolean enabled, int batchSize, long pollIntervalMs) {

        public Dispatcher {
            if (batchSize < 1 || batchSize > 1000) {
                throw new IllegalArgumentException("ledgerline.webhooks.dispatcher.batch-size must be 1–1000");
            }
            if (pollIntervalMs < 1) {
                throw new IllegalArgumentException("ledgerline.webhooks.dispatcher.poll-interval-ms must be positive");
            }
        }
    }
}
