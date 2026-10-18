package dev.ledgerline.api.webhooks;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Webhook configuration (FR-1.20). The tolerance is how far a {@code webhook-timestamp} may be
 * from the injected clock before the delivery is rejected as a replay; the spec's default is five
 * minutes.
 *
 * @param tolerance the accepted clock skew of a delivery timestamp
 */
@ConfigurationProperties(prefix = "ledgerline.webhooks")
public record WebhookProperties(Duration tolerance) {

    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(5);

    public WebhookProperties {
        if (tolerance == null) {
            tolerance = DEFAULT_TOLERANCE;
        }
        if (tolerance.isZero() || tolerance.isNegative()) {
            throw new IllegalArgumentException("ledgerline.webhooks.tolerance must be positive");
        }
    }
}
