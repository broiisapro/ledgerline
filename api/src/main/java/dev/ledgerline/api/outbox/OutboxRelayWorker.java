package dev.ledgerline.api.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives {@link OutboxRelay} on a fixed delay (decision K4). The relay itself is a plain bean, so
 * integration tests can run batches by hand with the worker switched off
 * ({@code ledgerline.outbox.relay.enabled=false}) and no test ever waits on a poll.
 */
@Component
@ConditionalOnProperty(prefix = "ledgerline.outbox.relay", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class OutboxRelayWorker {

    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelayWorker.class);

    private final OutboxRelay relay;

    public OutboxRelayWorker(OutboxRelay relay) {
        this.relay = relay;
    }

    @Scheduled(fixedDelayString = "${ledgerline.outbox.relay.poll-interval-ms:500}")
    public void poll() {
        try {
            relay.relayBatch();
        } catch (RuntimeException failure) {
            // a failed batch is retried on the next tick; the transaction already rolled back
            LOG.warn("the outbox relay batch failed and will be retried", failure);
        }
    }
}
