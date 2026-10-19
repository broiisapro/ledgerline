package dev.ledgerline.api.processor.events;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives {@link ProcessorEventConsumer} on a fixed delay. The consumer is a plain bean, so tests
 * and the demo can run a poll by hand; the worker only wakes the work up, and a failing poll logs
 * and waits for the next tick (nothing was committed, so the same events are read again).
 */
@Component
@ConditionalOnProperty(prefix = "ledgerline.processor.events", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class ProcessorEventWorker {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessorEventWorker.class);

    private final ProcessorEventConsumer consumer;

    public ProcessorEventWorker(ProcessorEventConsumer consumer) {
        this.consumer = consumer;
    }

    /** One poll of the processor feed. */
    @Scheduled(fixedDelayString = "${ledgerline.processor.events.poll-interval-ms:500}")
    public void poll() {
        try {
            int applied = consumer.pollOnce();
            if (applied > 0) {
                LOG.info("applied {} processor event(s)", applied);
            }
        } catch (RuntimeException failure) {
            LOG.warn("the processor event poll failed; the next tick retries", failure);
        }
    }
}
