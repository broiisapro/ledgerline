package dev.ledgerline.api.streaming;

import dev.ledgerline.api.outbox.OutboxProperties;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Drives {@link BrokerRelay} when {@code ledgerline.outbox.mode} includes the broker.
 *
 * <p>It has a thread of its own instead of a {@code @Scheduled} method: all fixed-delay jobs share
 * one thread, and a broker that doesn't answer would hold up webhooks, payouts and hold expiry.
 */
@Component
public class BrokerRelayWorker implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(BrokerRelayWorker.class);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private final BrokerRelay relay;
    private final boolean enabled;
    private final int batchSize;
    private final long pollIntervalMs;

    private Thread thread;
    private CountDownLatch stop;

    public BrokerRelayWorker(BrokerRelay relay, OutboxProperties properties) {
        this.relay = relay;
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
        if (thread != null) {
            return;
        }
        CountDownLatch stopped = new CountDownLatch(1);
        stop = stopped;
        thread = Thread.ofVirtual().name("broker-relay").start(() -> run(stopped));
    }

    private void run(CountDownLatch stopped) {
        try {
            boolean more = false;
            while (!stopped.await(more ? 0 : pollIntervalMs, TimeUnit.MILLISECONDS)) {
                more = poll();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** One batch; true when there is probably another one waiting. */
    private boolean poll() {
        try {
            return relay.relayBatch() >= batchSize;
        } catch (RuntimeException failure) {
            LOG.warn("the broker relay's batch failed and will be continued", failure);
            return false;
        }
    }

    /** Lets the batch in progress finish; what it can't finish in time is sent again after a restart. */
    @Override
    public synchronized void stop() {
        if (thread == null) {
            return;
        }
        stop.countDown();
        try {
            if (!thread.join(STOP_TIMEOUT)) {
                LOG.warn("the broker relay is still waiting for the broker and is abandoned");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        thread = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return thread != null;
    }
}
