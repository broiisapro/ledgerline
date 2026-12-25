package dev.ledgerline.api.streaming;

import dev.ledgerline.api.common.TransactionHelper;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.MetadataRecoveryStrategy;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** Runs one {@link EventConsumer} per handler, each on a thread of its own. */
public class EventConsumers implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(EventConsumers.class);
    private static final Duration POLL = Duration.ofMillis(500);
    /** Between two attempts when the broker or the database is away, or a topic doesn't exist yet. */
    private static final Duration PAUSE = Duration.ofSeconds(1);
    private static final Duration CATCH_UP_PATIENCE = Duration.ofSeconds(30);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private final boolean enabled;
    private final List<? extends EventHandler> handlers;
    private final StreamingProperties properties;
    private final DSLContext dsl;
    private final TransactionHelper transactions;
    private final Clock clock;

    private final List<Thread> threads = new ArrayList<>();
    private CountDownLatch stop;

    public EventConsumers(boolean enabled, List<? extends EventHandler> handlers, StreamingProperties properties,
            DSLContext dsl, TransactionHelper transactions, Clock clock) {
        this.enabled = enabled;
        this.handlers = List.copyOf(handlers);
        this.properties = properties;
        this.dsl = dsl;
        this.transactions = transactions;
        this.clock = clock;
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
        for (EventHandler handler : handlers) {
            threads.add(Thread.ofVirtual().name("consumer-" + handler.consumer()).start(() -> run(handler, stopped)));
        }
    }

    private void run(EventHandler handler, CountDownLatch stopped) {
        try (EventConsumer consumer = new EventConsumer(handler, this::connect, dsl, transactions, clock)) {
            Duration pause = Duration.ZERO;
            while (!stopped.await(pause.toMillis(), TimeUnit.MILLISECONDS)) {
                try {
                    consumer.pollOnce(POLL);
                    pause = consumer.isConnected() ? Duration.ZERO : PAUSE;
                } catch (RuntimeException failure) {
                    LOG.warn("consumer {} could not handle a batch and will try it again", handler.consumer(), failure);
                    pause = PAUSE;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Lets the handler consume, in the calling thread, everything it has not handled yet. In the
     * caller's transaction, if there is one, it is all or nothing.
     */
    public void catchUp(EventHandler handler) {
        try (EventConsumer consumer = new EventConsumer(handler, this::connect, dsl, transactions, clock)) {
            consumer.readToTheEnd(CATCH_UP_PATIENCE);
        }
    }

    /**
     * The positions are in the database, so the client neither commits nor guesses any.
     *
     * <p>By default the client forgets the topics' ids when no broker has answered for a while. It
     * then opens its fetch session with the topics' names and continues it with their ids. Redpanda
     * (seen with v26.2.8) answers such a session without an id, and the client drops every answer
     * without an error. So it has to keep what it knows.
     */
    private Consumer<String, byte[]> connect() {
        return new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.bootstrapServers(),
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none",
                ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false,
                ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10_000,
                ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000,
                CommonClientConfigs.METADATA_RECOVERY_STRATEGY_CONFIG, MetadataRecoveryStrategy.NONE.name),
                new StringDeserializer(), new ByteArrayDeserializer());
    }

    /** Lets the batches in progress finish; one that can't is rolled back and read again. */
    @Override
    public synchronized void stop() {
        if (!isRunning()) {
            return;
        }
        stop.countDown();
        try {
            for (Thread thread : threads) {
                if (!thread.join(STOP_TIMEOUT)) {
                    LOG.warn("{} did not stop in time and is abandoned", thread.getName());
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        threads.clear();
    }

    @Override
    public synchronized boolean isRunning() {
        return !threads.isEmpty();
    }
}
