package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_BROKER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.outbox.OutboxMode;
import dev.ledgerline.api.outbox.OutboxProperties;
import dev.ledgerline.api.streaming.BrokerSender.Confirmed;
import dev.ledgerline.api.streaming.BrokerSender.Message;
import dev.ledgerline.api.streaming.BrokerSender.Outcome;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The broker dies in the middle of a batch and comes back: every committed event is on the topic,
 * and within a key the events are in the order they were committed.
 *
 * <p>Run it with {@code -Pledgerline.streaming=true}.
 */
@Tag("streaming")
class BrokerKillMidBatchIT extends PostgresIT {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final int KEYS = 10;
    private static final int EVENTS_PER_KEY = 40;
    /** Five rounds of ten keys. */
    private static final int BATCH = 50;
    /** The third round of the fourth batch, so a part of that batch is already confirmed. */
    private static final int KILL_AT_ROUND = 18;
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(2);

    @Autowired
    private EventPublisher publisher;
    @Autowired
    private DSLContext dsl;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private TransactionHelper transactions;
    @Autowired
    private WebhookEnvelopeRenderer envelopes;
    @Autowired
    private IdGenerator ids;
    @Autowired
    private Clock clock;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void noLossNoReorderPerKey() throws Exception {
        try (RedpandaBroker broker = new RedpandaBroker().start()) {
            StreamingProperties settings = settings(broker);
            KafkaBrokerSender sender = new KafkaBrokerSender(settings);
            try {
                Result result = killTheBrokerWhileRelaying(broker, settings, sender);

                assertTrue(result.failedRounds() > 0, "the broker must have died while the relay needed it");
                assertEquals(Set.of(), result.lost(), "committed events that never reached the topic");
                assertEquals(result.committed(), result.arrived(), "order within each key");
            } finally {
                sender.close();
            }
        }
    }

    /**
     * The proof that the test above can fail: a relay that takes a message as sent before the broker
     * has confirmed it loses what was on its way.
     */
    @Test
    void withoutWaitingForTheConfirmationEventsAreLost() throws Exception {
        try (RedpandaBroker broker = new RedpandaBroker().start();
                FireAndForgetSender sender = new FireAndForgetSender(broker)) {
            StreamingProperties settings = settings(broker);

            Result result = killTheBrokerWhileRelaying(broker, settings, sender);

            assertFalse(result.lost().isEmpty(), "events recorded while the broker was dead can't have arrived");
        }
    }

    private Result killTheBrokerWhileRelaying(RedpandaBroker broker, StreamingProperties settings, BrokerSender sender)
            throws Exception {
        sendWhatOtherTestsLeft(settings);
        Map<String, List<String>> committed = commitEvents();
        Set<String> all = new HashSet<>();
        committed.values().forEach(all::addAll);

        AtomicInteger rounds = new AtomicInteger();
        AtomicInteger failedRounds = new AtomicInteger();
        BrokerSender killing = messages -> {
            Thread killer = null;
            if (rounds.incrementAndGet() == KILL_AT_ROUND) {
                killer = Thread.ofPlatform().start(broker::kill);
            }
            Outcome outcome = sender.send(messages);
            join(killer);
            if (outcome.failure().isPresent()) {
                failedRounds.incrementAndGet();
            }
            return outcome;
        };
        OutboxProperties outbox = new OutboxProperties(OutboxMode.BOTH, new OutboxProperties.Relay(true, BATCH, 50));
        BrokerRelayWorker worker = new BrokerRelayWorker(List.of(new BrokerRelay(dsl, dataSource,
                transactions, killing, envelopes, clock, outbox, settings)), outbox);
        worker.start();
        try {
            await("the broker's death", () -> rounds.get() >= KILL_AT_ROUND);
            // long enough for messages on their way to time out
            Thread.sleep(DELIVERY_TIMEOUT.multipliedBy(3));
            broker.restart();
            await("every event to be recorded", () -> recorded(all) == all.size());
        } finally {
            worker.stop();
        }

        Map<String, List<String>> arrived = readFirstArrivals(broker, committed.keySet());
        Set<String> lost = new HashSet<>(all);
        arrived.values().forEach(lost::removeAll);
        return new Result(committed, arrived, lost, failedRounds.get());
    }

    /**
     * @param committed per key, the event ids in the order they were committed
     * @param arrived the same from the topic, without repeats
     */
    private record Result(Map<String, List<String>> committed, Map<String, List<String>> arrived, Set<String> lost,
                          int failedRounds) {
    }

    /** The database is shared; a sender that confirms everything gets the older events out of the way. */
    private void sendWhatOtherTestsLeft(StreamingProperties settings) {
        BrokerRelay relay = new BrokerRelay(dsl, dataSource, transactions,
                messages -> new Outcome(messages.stream().map(message -> new Confirmed(message, 0, 0)).toList(),
                        Optional.empty()),
                envelopes, clock, new OutboxProperties(OutboxMode.BOTH, new OutboxProperties.Relay(true, 1_000, 50)),
                settings);
        while (relay.relayBatch() > 0) {
            // one batch at a time
        }
    }

    private Map<String, List<String>> commitEvents() {
        MerchantId merchant = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", merchant.value(), "broker-kill-it");
        Map<String, List<String>> perKey = new LinkedHashMap<>();
        for (int key = 0; key < KEYS; key++) {
            perKey.put(ids.next("po"), new ArrayList<>());
        }
        for (int i = 0; i < EVENTS_PER_KEY; i++) {
            for (String key : perKey.keySet()) {
                transactions.inTransaction(() -> publisher.publish(new DomainEvent("payout.paid", "payout", key,
                        merchant, Map.of("id", key), clock.instant())));
            }
        }
        dsl.select(OUTBOX_EVENTS.AGGREGATE_ID, OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.in(perKey.keySet()))
                .orderBy(OUTBOX_EVENTS.SEQ)
                .forEach(row -> perKey.get(row.value1()).add(row.value2()));
        return perKey;
    }

    private int recorded(Set<String> events) {
        return dsl.fetchCount(OUTBOX_BROKER_OFFSETS, OUTBOX_BROKER_OFFSETS.EVENT_ID.in(events));
    }

    /** Reads the whole topic the way a consumer does: an id it has seen before is skipped. */
    private static Map<String, List<String>> readFirstArrivals(RedpandaBroker broker, Set<String> keys) {
        Map<String, Set<String>> perKey = new LinkedHashMap<>();
        keys.forEach(key -> perKey.put(key, new LinkedHashSet<>()));
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(
                Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.bootstrapServers()),
                new StringDeserializer(), new ByteArrayDeserializer())) {
            List<TopicPartition> partitions = consumer.partitionsFor(Topics.PAYOUTS).stream()
                    .map(info -> new TopicPartition(info.topic(), info.partition()))
                    .toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            while (partitions.stream().anyMatch(partition -> consumer.position(partition) < end.get(partition))) {
                for (ConsumerRecord<String, byte[]> message : consumer.poll(Duration.ofMillis(500))) {
                    if (perKey.containsKey(message.key())) {
                        perKey.get(message.key()).add(JSON.readTree(message.value()).get("id").stringValue());
                    }
                }
            }
        }
        Map<String, List<String>> arrived = new LinkedHashMap<>();
        perKey.forEach((key, events) -> arrived.put(key, List.copyOf(events)));
        return arrived;
    }

    private static StreamingProperties settings(RedpandaBroker broker) {
        return new StreamingProperties(broker.bootstrapServers(), 3, DELIVERY_TIMEOUT, Duration.ofMinutes(10));
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "waited too long for " + what);
            Thread.sleep(50);
        }
    }

    private static void join(Thread killer) {
        if (killer != null) {
            try {
                killer.join();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The broken version: every message counts as confirmed as soon as it is handed to the client. */
    private static final class FireAndForgetSender implements BrokerSender, AutoCloseable {

        private final Producer<String, byte[]> producer;

        FireAndForgetSender(RedpandaBroker broker) {
            int timeout = Math.toIntExact(DELIVERY_TIMEOUT.toMillis());
            producer = new KafkaProducer<>(Map.of(
                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.bootstrapServers(),
                    ProducerConfig.LINGER_MS_CONFIG, 0,
                    ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, timeout / 2,
                    ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, timeout,
                    // the client forgets the topic when the broker dies; with the default it would
                    // hold a message back until the broker returns, and sometimes nothing got lost
                    ProducerConfig.MAX_BLOCK_MS_CONFIG, 20),
                    new StringSerializer(), new ByteArraySerializer());
            learnTheTopic();
        }

        /** With so little patience the first message would fail although the broker is well. */
        private void learnTheTopic() {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (true) {
                try {
                    producer.partitionsFor(Topics.PAYOUTS);
                    return;
                } catch (TimeoutException notYet) {
                    if (System.nanoTime() > deadline) {
                        throw notYet;
                    }
                }
            }
        }

        @Override
        public Outcome send(List<Message> messages) {
            messages.forEach(message -> producer.send(
                    new ProducerRecord<>(message.topic(), message.key(), message.body())));
            return new Outcome(messages.stream().map(message -> new Confirmed(message, 0, 0)).toList(),
                    Optional.empty());
        }

        @Override
        public void close() {
            producer.close();
        }
    }
}
