package dev.ledgerline.api.idempotency;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Idempotency configuration (decision K3): how long a key stays replayable
 * ({@code ledgerline.idempotency.ttl}, 24 h per FR-1.18) and the default lease a claim holds it for
 * before a crashed request's key becomes reclaimable ({@code ledgerline.idempotency.lease}).
 */
@ConfigurationProperties(prefix = "ledgerline.idempotency")
public record IdempotencyProperties(Duration ttl, Duration lease) {

    public static final Duration DEFAULT_TTL = Duration.ofHours(24);
    public static final Duration DEFAULT_LEASE = Duration.ofSeconds(30);

    public IdempotencyProperties {
        if (ttl == null) {
            ttl = DEFAULT_TTL;
        }
        if (lease == null) {
            lease = DEFAULT_LEASE;
        }
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ledgerline.idempotency.ttl must be positive");
        }
        if (lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("ledgerline.idempotency.lease must be positive");
        }
    }
}
