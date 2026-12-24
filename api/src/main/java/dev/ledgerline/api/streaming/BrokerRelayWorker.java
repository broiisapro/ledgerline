package dev.ledgerline.api.streaming;

import dev.ledgerline.api.outbox.OutboxProperties;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Drives the relays when {@code ledgerline.outbox.mode} includes the broker.
 *
 * <p>Each relay has a thread of its own instead of a {@code @Scheduled} method: all fixed-delay jobs
 * share one thread, and a broker that doesn't answer would hold up webhooks, payouts and hold expiry.
 */
@Component
public class BrokerRelayWorker implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(BrokerRelayWorker.class);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private final List<BatchRelay> relays;
    private final boolean enabled;
    private final int batchSize;
    private final long pollIntervalMs;

    private List<Thread> threads = List.of();
    private CountDownLatch stop;

    public BrokerRelayWorker(List<BatchRelay> relays, OutboxProperties properties) {
        this.relays = List.copyOf(relays);
        this.enabled = properties.mode().sendsToBroker() && properties.relay().enabled();
        this.batchSize = properties.relay().batchSize();
        this.pollIntervalMs = properties.relay().pollIntervalMs();
    }

    @Override
    public boolean isAutoStartup() {
        return enabled;
    }

    @Override
    public synchronized void start() {
        if (isRunning()) {
            return;
        }
        CountDownLatch stopped = new CountDownLatch(1);
        stop = stopped;
        threads = relays.stream()
                .map(relay -> Thread.ofVirtual().name("broker-relay-" + relay.name()).start(() -> run(relay, stopped)))
                .toList();
    }

    private void run(BatchRelay relay, CountDownLatch stopped) {
        try {
            boolean more = false;
            while (!stopped.await(more ? 0 : pollIntervalMs, TimeUnit.MILLISECONDS)) {
                more = poll(relay);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** One batch; true when there is probably another one waiting. */
    private boolean poll(BatchRelay relay) {
        try {
            return relay.relayBatch() >= batchSize;
        } catch (RuntimeException failure) {
            LOG.warn("a batch of the {} relay failed and will be continued", relay.name(), failure);
            return false;
        }
    }

    /** Lets the batches in progress finish; what they can't finish in time is sent again after a restart. */
    @Override
    public synchronized void stop() {
        if (!isRunning()) {
            return;
        }
        stop.countDown();
        long deadline = System.nanoTime() + STOP_TIMEOUT.toNanos();
        try {
            for (Thread thread : threads) {
                if (!thread.join(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())))) {
                    LOG.warn("{} is still waiting for the broker and is abandoned", thread.getName());
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        threads = List.of();
    }

    @Override
    public synchronized boolean isRunning() {
        return !threads.isEmpty();
    }
}
