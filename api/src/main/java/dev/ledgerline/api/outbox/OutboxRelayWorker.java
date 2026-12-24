package dev.ledgerline.api.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives {@link OutboxRelay} on a fixed delay. The relay itself is a plain bean, so integration
 * tests can run batches by hand with the worker switched off
 * ({@code ledgerline.outbox.relay.enabled=false}) and no test ever waits on a poll. In a mode that
 * sends no webhooks the worker does nothing and the events keep waiting for it.
 */
@Component
@ConditionalOnProperty(prefix = "ledgerline.outbox.relay", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class OutboxRelayWorker {

    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelayWorker.class);

    private final OutboxRelay relay;
    private final OutboxMode mode;

    public OutboxRelayWorker(OutboxRelay relay, OutboxProperties properties) {
        this.relay = relay;
        this.mode = properties.mode();
    }

    @Scheduled(fixedDelayString = "${ledgerline.outbox.relay.poll-interval-ms:500}")
    public void poll() {
        if (!mode.sendsWebhooks()) {
            return;
        }
        try {
            relay.relayBatch();
        } catch (RuntimeException failure) {
            // a failed batch is retried on the next tick; the transaction already rolled back
            LOG.warn("the outbox relay batch failed and will be retried", failure);
        }
    }
}
