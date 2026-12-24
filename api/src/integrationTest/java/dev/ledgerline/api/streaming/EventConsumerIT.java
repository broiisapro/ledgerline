package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.CONSUMER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.RM_MERCHANT_DAILY_SUMMARY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Every event takes effect exactly once, against real PostgreSQL and the client library's own
 * stand-in for a broker. The handler counts, because a counter shows a lost and a repeated event.
 */
class EventConsumerIT extends PostgresIT {

    private static final String TOPIC = "test.events";
    private static final TopicPartition PARTITION = new TopicPartition(TOPIC, 0);
    private static final Duration NO_WAIT = Duration.ZERO;
    private static final LocalDate DAY = LocalDate.of(2026, 10, 17);
    private static final Instant NOON = Instant.parse("2026-10-17T12:00:00Z");

    @Autowired
    private DSLContext dsl;
    @Autowired
    private TransactionHelper transactions;
    @Autowired
    private IdGenerator ids;
    @Autowired
    private Clock clock;

    /** The topic's messages, which outlive every connection. */
    private final List<String> log = new ArrayList<>();
    private boolean topicExists = true;
    private CountingHandler handler;

    @BeforeEach
    void newConsumerName() {
        handler = new CountingHandler(ids.next("test"));
    }

    @Test
    void aRepeatedEventIsAppliedOnce() {
        log.addAll(List.of("evt_a", "evt_b", "evt_a"));
        EventConsumer consumer = consumer(handler);

        assertEquals(3, consumer.pollOnce(NO_WAIT));
        assertEquals(2, handler.count(), "a repeat in the same batch");

        log.add("evt_b");
        try (EventConsumer restarted = consumer(handler)) {
            assertEquals(1, restarted.pollOnce(NO_WAIT));
        }
        assertEquals(2, handler.count(), "a repeat in a later batch and after a restart");
        assertEquals(4, savedPosition());
    }

    @Test
    void aBatchThatFailsHalfwayLeavesNothingBehindAndIsReadAgain() {
        log.addAll(List.of("evt_a", "evt_b", "evt_c"));
        handler.failOn = "evt_c";
        EventConsumer consumer = consumer(handler);

        assertThrows(IllegalStateException.class, () -> consumer.pollOnce(NO_WAIT));
        assertEquals(0, handler.count(), "rows of a failed batch");
        assertEquals(-1, savedPosition(), "position of a failed batch");

        handler.failOn = null;
        assertEquals(3, consumer.pollOnce(NO_WAIT), "the same consumer reads them again");
        assertEquals(3, handler.count());
        assertEquals(3, savedPosition());
    }

    @Test
    void aRestartInTheMiddleOfABatchNeitherLosesNorRepeats() {
        log.addAll(List.of("evt_a", "evt_b"));
        try (EventConsumer consumer = consumer(handler)) {
            consumer.pollOnce(NO_WAIT);
        }
        log.addAll(List.of("evt_c", "evt_d", "evt_e"));
        handler.failOn = "evt_d";
        try (EventConsumer dying = consumer(handler)) {
            assertThrows(IllegalStateException.class, () -> dying.pollOnce(NO_WAIT));
        }
        handler.failOn = null;

        try (EventConsumer restarted = consumer(handler)) {
            assertEquals(3, restarted.pollOnce(NO_WAIT), "only what was not saved");
        }
        assertEquals(5, handler.count());
        assertEquals(List.of("evt_a", "evt_b", "evt_c", "evt_c", "evt_d", "evt_e"), handler.applied);
        assertEquals(5, savedPosition());
    }

    @Test
    void theSlowerOfTwoInstancesDropsWhatTheOtherHasHandled() {
        log.addAll(List.of("evt_a", "evt_b"));
        EventConsumer fast = consumer(handler);
        assertEquals(2, fast.pollOnce(NO_WAIT));
        log.add("evt_c");
        EventConsumer slow = consumerOvertakenBy(() -> fast.pollOnce(NO_WAIT));

        assertEquals(0, slow.pollOnce(NO_WAIT), "the position moved while it was reading");
        log.add("evt_d");
        assertEquals(1, slow.pollOnce(NO_WAIT), "it continues where the other one stopped");

        assertEquals(4, handler.count());
        assertEquals(4, savedPosition());
    }

    @Test
    void aBrokerThatStartedAgainIsReadFromItsFirstMessage() {
        log.addAll(List.of("evt_a", "evt_b", "evt_c"));
        try (EventConsumer consumer = consumer(handler)) {
            consumer.pollOnce(NO_WAIT);
        }
        log.clear();
        log.addAll(List.of("evt_c", "evt_d"));

        try (EventConsumer consumer = consumer(handler)) {
            assertEquals(2, consumer.pollOnce(NO_WAIT));
        }
        assertEquals(4, handler.count(), "evt_c was known, evt_d was not");
        assertEquals(2, savedPosition());
    }

    @Test
    void aMissingTopicIsWaitedFor() {
        topicExists = false;
        EventConsumer consumer = consumer(handler);
        assertEquals(0, consumer.pollOnce(NO_WAIT));

        topicExists = true;
        log.add("evt_a");
        assertEquals(1, consumer.pollOnce(NO_WAIT));
        assertEquals(1, handler.count());
    }

    @Test
    void theHandlerGetsTheEventAndItsTimeIsKept() {
        log.add("evt_a");
        try (EventConsumer consumer = consumer(handler)) {
            consumer.pollOnce(NO_WAIT);
        }

        assertEquals("evt_a", handler.last.id());
        assertEquals("payout.paid", handler.last.type());
        assertEquals("key-evt_a", handler.last.key());
        assertEquals(NOON, handler.last.created());
        assertEquals("evt_a", handler.last.object().get("name").stringValue());
        assertEquals(NOON, dsl.select(CONSUMER_OFFSETS.LAST_EVENT_AT).from(CONSUMER_OFFSETS)
                .where(CONSUMER_OFFSETS.CONSUMER.eq(handler.consumer()))
                .fetchSingle(CONSUMER_OFFSETS.LAST_EVENT_AT).toInstant());
    }

    private EventConsumer consumer(EventHandler forHandler) {
        return new EventConsumer(forHandler, () -> connection(() -> {
        }), dsl, transactions, clock);
    }

    /** An instance whose first poll reads its messages, and then lets {@code meanwhile} happen. */
    private EventConsumer consumerOvertakenBy(Runnable meanwhile) {
        boolean[] first = {true};
        return new EventConsumer(handler, () -> {
            boolean interrupted = first[0];
            first[0] = false;
            return connection(interrupted ? meanwhile : () -> {
            });
        }, dsl, transactions, clock);
    }

    /** A new connection to the log; {@code duringPoll} runs between reading and handling. */
    private Consumer<String, byte[]> connection(Runnable duringPoll) {
        MockConsumer<String, byte[]> connection = new MockConsumer<>("none") {
            private int delivered;

            @Override
            public synchronized ConsumerRecords<String, byte[]> poll(Duration timeout) {
                for (; delivered < log.size(); delivered++) {
                    addRecord(message(delivered, log.get(delivered)));
                }
                var messages = super.poll(timeout);
                duringPoll.run();
                return messages;
            }

            @Override
            public synchronized Map<TopicPartition, Long> endOffsets(Collection<TopicPartition> partitions) {
                return Map.of(PARTITION, (long) log.size());
            }
        };
        if (topicExists) {
            Node node = new Node(0, "localhost", 9092);
            connection.updatePartitions(TOPIC, List.of(new PartitionInfo(TOPIC, 0, node, new Node[] {node},
                    new Node[] {node})));
        }
        connection.updateBeginningOffsets(Map.of(PARTITION, 0L));
        return connection;
    }

    private static ConsumerRecord<String, byte[]> message(long offset, String eventId) {
        String body = """
                {"id":"%s","type":"payout.paid","api_version":"2026-11-01","created":"%s",\
                "data":{"object":{"name":"%s"}}}""".formatted(eventId, NOON, eventId);
        return new ConsumerRecord<>(TOPIC, 0, offset, "key-" + eventId, body.getBytes(StandardCharsets.UTF_8));
    }

    /** The saved position, or -1 when there is none. */
    private long savedPosition() {
        Long next = dsl.select(CONSUMER_OFFSETS.NEXT_OFFSET).from(CONSUMER_OFFSETS)
                .where(CONSUMER_OFFSETS.CONSUMER.eq(handler.consumer()))
                .fetchOne(CONSUMER_OFFSETS.NEXT_OFFSET);
        return next == null ? -1 : next;
    }

    /** Adds one to a row of its own for every event. */
    private final class CountingHandler implements EventHandler {

        private final String name;
        final List<String> applied = new ArrayList<>();
        ConsumedEvent last;
        String failOn;

        CountingHandler(String name) {
            this.name = name;
        }

        @Override
        public String consumer() {
            return name;
        }

        @Override
        public Set<String> topics() {
            return Set.of(TOPIC);
        }

        @Override
        public void apply(ConsumedEvent event) {
            if (event.id().equals(failOn)) {
                throw new IllegalStateException("died at " + event.id());
            }
            applied.add(event.id());
            last = event;
            dsl.insertInto(RM_MERCHANT_DAILY_SUMMARY)
                    .columns(RM_MERCHANT_DAILY_SUMMARY.MERCHANT_ID, RM_MERCHANT_DAILY_SUMMARY.SUMMARY_DATE,
                            RM_MERCHANT_DAILY_SUMMARY.CURRENCY, RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT,
                            RM_MERCHANT_DAILY_SUMMARY.UPDATED_AT)
                    .values(name, DAY, "CAD", 1, NOON.atOffset(ZoneOffset.UTC))
                    .onConflict(RM_MERCHANT_DAILY_SUMMARY.MERCHANT_ID, RM_MERCHANT_DAILY_SUMMARY.SUMMARY_DATE,
                            RM_MERCHANT_DAILY_SUMMARY.CURRENCY)
                    .doUpdate()
                    .set(RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT, RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT.plus(1))
                    .execute();
        }

        int count() {
            Integer count = dsl.select(RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT).from(RM_MERCHANT_DAILY_SUMMARY)
                    .where(RM_MERCHANT_DAILY_SUMMARY.MERCHANT_ID.eq(name))
                    .fetchOne(RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT);
            return count == null ? 0 : count;
        }
    }
}
