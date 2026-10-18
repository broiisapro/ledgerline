package dev.ledgerline.api.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Outbox configuration (decision K4): the relay polls in batches, oldest {@code seq} first.
 *
 * @param relay relay settings
 */
@ConfigurationProperties(prefix = "ledgerline.outbox")
public record OutboxProperties(Relay relay) {

    public OutboxProperties {
        if (relay == null) {
            relay = new Relay(true, 100, 500);
        }
    }

    public record Relay(boolean enabled, int batchSize, long pollIntervalMs) {

        public Relay {
            if (batchSize < 1 || batchSize > 10_000) {
                throw new IllegalArgumentException("ledgerline.outbox.relay.batch-size must be 1–10000");
            }
            if (pollIntervalMs < 1) {
                throw new IllegalArgumentException("ledgerline.outbox.relay.poll-interval-ms must be positive");
            }
        }
    }
}
