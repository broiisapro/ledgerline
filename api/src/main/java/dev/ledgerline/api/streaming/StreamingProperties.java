package dev.ledgerline.api.streaming;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The connection to the message broker.
 *
 * @param bootstrapServers the broker's address, {@code host:port}
 * @param partitions partitions of a topic the relay creates
 * @param deliveryTimeout how long one message may take, including the client's own retries
 * @param settleTime how long after an event number was first seen a lower one may still appear
 */
@ConfigurationProperties(prefix = "ledgerline.streaming")
public record StreamingProperties(@DefaultValue("localhost:19092") String bootstrapServers,
                                  @DefaultValue("3") int partitions,
                                  @DefaultValue("30s") Duration deliveryTimeout,
                                  @DefaultValue("10m") Duration settleTime) {

    public StreamingProperties {
        if (bootstrapServers.isBlank()) {
            throw new IllegalArgumentException("ledgerline.streaming.bootstrap-servers must not be empty");
        }
        if (partitions < 1) {
            throw new IllegalArgumentException("ledgerline.streaming.partitions must be positive");
        }
        if (deliveryTimeout.toMillis() < 1_000 || deliveryTimeout.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new IllegalArgumentException("ledgerline.streaming.delivery-timeout must be 1s to 10m");
        }
        if (settleTime.isNegative()) {
            throw new IllegalArgumentException("ledgerline.streaming.settle-time must not be negative");
        }
    }
}
