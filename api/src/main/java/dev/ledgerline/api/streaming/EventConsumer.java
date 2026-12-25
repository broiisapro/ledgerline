package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.CONSUMER_DEDUPE;
import static dev.ledgerline.db.jooq.Tables.CONSUMER_OFFSETS;

import dev.ledgerline.api.common.TransactionHelper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.jooq.Condition;
import org.jooq.DSLContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Feeds one {@link EventHandler} from its topics, so that every event takes effect exactly once.
 *
 * <p>One transaction holds the handler's rows, the ids of the events it handled and the position to
 * continue from. After a crash at any moment all three are there or none is. The position is never
 * committed to the broker, and a repeated event is recognised by its id.
 *
 * <p>Several instances may run the same consumer. The one whose transaction finds that the position
 * has moved since it read the messages drops them and continues from the new position.
 *
 * <p>Not thread-safe: one thread polls.
 */
class EventConsumer implements AutoCloseable {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final EventHandler handler;
    private final Supplier<Consumer<String, byte[]>> connections;
    private final DSLContext dsl;
    private final TransactionHelper transactions;
    private final Clock clock;

    private Consumer<String, byte[]> connection;
    /** Per partition, the saved position the messages of the next poll start from. */
    private final Map<TopicPartition, Long> positions = new HashMap<>();

    EventConsumer(EventHandler handler, Supplier<Consumer<String, byte[]>> connections, DSLContext dsl,
            TransactionHelper transactions, Clock clock) {
        this.handler = handler;
        this.connections = connections;
        this.dsl = dsl;
        this.transactions = transactions;
        this.clock = clock;
    }

    /**
     * Handles the messages of one poll, and waits up to {@code timeout} for the first.
     *
     * @return how many messages were read, repeated ones included; 0 also when a topic doesn't exist
     *         yet or another instance was faster
     */
    int pollOnce(Duration timeout) {
        try {
            if (!connect()) {
                return 0;
            }
            ConsumerRecords<String, byte[]> messages = connection.poll(timeout);
            if (messages.isEmpty()) {
                return 0;
            }
            Map<TopicPartition, Long> next = new HashMap<>();
            transactions.inTransaction(() -> {
                // always in the same order, so that two instances can't wait for each other
                for (TopicPartition partition : sorted(messages)) {
                    next.put(partition, handle(partition, messages.records(partition)));
                }
            });
            positions.putAll(next);
            return messages.count();
        } catch (PositionMovedException anotherInstance) {
            close();
            return 0;
        } catch (RuntimeException failure) {
            // the client has moved past these messages, the database has not
            close();
            throw failure;
        }
    }

    /**
     * Handles every message the topics hold at the time of the call.
     *
     * @param patience how long to wait for the next message before giving up
     * @throws IllegalStateException when the messages stop coming before the end
     */
    void readToTheEnd(Duration patience) {
        if (!connect()) {
            throw new IllegalStateException("a topic of " + handler.consumer() + " does not exist");
        }
        Map<TopicPartition, Long> ends = connection.endOffsets(positions.keySet());
        while (ends.entrySet().stream().anyMatch(end -> positions.get(end.getKey()) < end.getValue())) {
            if (pollOnce(patience) == 0) {
                throw new IllegalStateException("no more messages for " + handler.consumer() + " before the end");
            }
        }
    }

    /** False after a failure, and while a topic doesn't exist. */
    boolean isConnected() {
        return connection != null;
    }

    private long handle(TopicPartition partition, List<ConsumerRecord<String, byte[]>> messages) {
        lockPosition(partition);
        Instant lastEventAt = Instant.MIN;
        for (ConsumerRecord<String, byte[]> message : messages) {
            ConsumedEvent event = parse(message);
            if (isNew(event)) {
                handler.apply(event);
            }
            if (event.created().isAfter(lastEventAt)) {
                lastEventAt = event.created();
            }
        }
        long next = messages.getLast().offset() + 1;
        dsl.update(CONSUMER_OFFSETS)
                .set(CONSUMER_OFFSETS.NEXT_OFFSET, next)
                .set(CONSUMER_OFFSETS.LAST_EVENT_AT, lastEventAt.atOffset(ZoneOffset.UTC))
                .set(CONSUMER_OFFSETS.UPDATED_AT, now())
                .where(isAt(partition))
                .execute();
        return next;
    }

    /** Locks the partition's row, and fails when it is not where this instance started reading. */
    private void lockPosition(TopicPartition partition) {
        long expected = positions.get(partition);
        dsl.insertInto(CONSUMER_OFFSETS)
                .columns(CONSUMER_OFFSETS.CONSUMER, CONSUMER_OFFSETS.TOPIC, CONSUMER_OFFSETS.PARTITION_NO,
                        CONSUMER_OFFSETS.NEXT_OFFSET, CONSUMER_OFFSETS.UPDATED_AT)
                .values(handler.consumer(), partition.topic(), partition.partition(), expected, now())
                .onConflictDoNothing()
                .execute();
        long saved = dsl.select(CONSUMER_OFFSETS.NEXT_OFFSET).from(CONSUMER_OFFSETS)
                .where(isAt(partition))
                .forUpdate()
                .fetchSingle(CONSUMER_OFFSETS.NEXT_OFFSET);
        if (saved != expected) {
            throw new PositionMovedException();
        }
    }

    private boolean isNew(ConsumedEvent event) {
        return dsl.insertInto(CONSUMER_DEDUPE)
                .columns(CONSUMER_DEDUPE.CONSUMER, CONSUMER_DEDUPE.EVENT_ID, CONSUMER_DEDUPE.CONSUMED_AT)
                .values(handler.consumer(), event.id(), now())
                .onConflictDoNothing()
                .execute() == 1;
    }

    private static ConsumedEvent parse(ConsumerRecord<String, byte[]> message) {
        JsonNode envelope = JSON.readTree(message.value());
        return new ConsumedEvent(envelope.required("id").stringValue(), envelope.required("type").stringValue(),
                message.key(), Instant.parse(envelope.required("created").stringValue()),
                envelope.required("data").required("object"));
    }

    /** Connects at the saved positions; false while one of the topics doesn't exist. */
    private boolean connect() {
        if (connection != null) {
            return true;
        }
        connection = connections.get();
        List<TopicPartition> partitions = handler.topics().stream()
                .flatMap(topic -> connection.partitionsFor(topic).stream())
                .map((PartitionInfo info) -> new TopicPartition(info.topic(), info.partition()))
                .toList();
        if (partitions.stream().map(TopicPartition::topic).distinct().count() < handler.topics().size()) {
            close();
            return false;
        }
        connection.assign(partitions);
        Map<TopicPartition, Long> ends = connection.endOffsets(partitions);
        for (TopicPartition partition : partitions) {
            long position = startAt(partition, ends.get(partition));
            connection.seek(partition, position);
            positions.put(partition, position);
        }
        return true;
    }

    /**
     * The saved position, or the first message when there is none. A position behind the topic's end
     * belongs to a broker that has lost its data and started again; its messages are read from the
     * first one, and those that are not new are recognised by their ids.
     */
    private long startAt(TopicPartition partition, long end) {
        Long saved = dsl.select(CONSUMER_OFFSETS.NEXT_OFFSET).from(CONSUMER_OFFSETS)
                .where(isAt(partition))
                .fetchOne(CONSUMER_OFFSETS.NEXT_OFFSET);
        if (saved == null) {
            return 0;
        }
        if (saved <= end) {
            return saved;
        }
        dsl.update(CONSUMER_OFFSETS)
                .set(CONSUMER_OFFSETS.NEXT_OFFSET, 0L)
                .set(CONSUMER_OFFSETS.UPDATED_AT, now())
                .where(isAt(partition).and(CONSUMER_OFFSETS.NEXT_OFFSET.eq(saved)))
                .execute();
        return 0;
    }

    private Condition isAt(TopicPartition partition) {
        return CONSUMER_OFFSETS.CONSUMER.eq(handler.consumer())
                .and(CONSUMER_OFFSETS.TOPIC.eq(partition.topic()))
                .and(CONSUMER_OFFSETS.PARTITION_NO.eq(partition.partition()));
    }

    private static List<TopicPartition> sorted(ConsumerRecords<String, byte[]> messages) {
        return messages.partitions().stream()
                .sorted(Comparator.comparing(TopicPartition::topic).thenComparing(TopicPartition::partition))
                .toList();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /** Ends the connection; the next poll starts again from the saved positions. */
    @Override
    public void close() {
        positions.clear();
        Consumer<String, byte[]> current = connection;
        connection = null;
        if (current != null) {
            current.close();
        }
    }

    /** Another instance has handled these messages; rolls the transaction back. */
    private static final class PositionMovedException extends RuntimeException {

        private static final long serialVersionUID = 1L;
    }
}
