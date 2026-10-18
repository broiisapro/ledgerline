package dev.ledgerline.api.webhooks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives {@link WebhookDispatcher} on a fixed delay (FR-1.20). Integration tests switch it off and
 * call {@code dispatchDue()} by hand, so no test waits on a poll.
 */
@Component
@ConditionalOnProperty(prefix = "ledgerline.webhooks.dispatcher", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class WebhookDispatcherWorker {

    private static final Logger LOG = LoggerFactory.getLogger(WebhookDispatcherWorker.class);

    private final WebhookDispatcher dispatcher;

    public WebhookDispatcherWorker(WebhookDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Scheduled(fixedDelayString = "${ledgerline.webhooks.dispatcher.poll-interval-ms:1000}")
    public void poll() {
        try {
            dispatcher.dispatchDue();
        } catch (RuntimeException failure) {
            // a failed batch is retried on the next tick; the transactions already rolled back
            LOG.warn("the webhook dispatcher batch failed and will be retried", failure);
        }
    }
}
