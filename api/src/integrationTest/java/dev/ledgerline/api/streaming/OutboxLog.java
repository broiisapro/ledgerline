package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.CONSUMER_DEDUPE;
import static dev.ledgerline.db.jooq.Tables.CONSUMER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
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
import org.jooq.Record;

/**
 * Stands in for the relay and the broker: the outbox events of the whole test database, in the
 * messages the relay would send, read by the real {@link EventConsumer}.
 */
public final class OutboxLog {

    private final DSLContext dsl;
    private final WebhookEnvelopeRenderer envelopes;
    private final TransactionHelper transactions;
    private final Clock clock;

    private final Set<String> sent = new HashSet<>();
    private final Map<String, List<ConsumerRecord<String, byte[]>>> topics = new HashMap<>();

    public OutboxLog(DSLContext dsl, WebhookEnvelopeRenderer envelopes, TransactionHelper transactions, Clock clock) {
        this.dsl = dsl;
        this.envelopes = envelopes;
        this.transactions = transactions;
        this.clock = clock;
    }

    /** Makes the consumer start at the first message again. Its own rows are the caller's business. */
    public static void rewind(DSLContext dsl, String consumer) {
        dsl.deleteFrom(CONSUMER_DEDUPE).where(CONSUMER_DEDUPE.CONSUMER.eq(consumer)).execute();
        dsl.update(CONSUMER_OFFSETS).set(CONSUMER_OFFSETS.NEXT_OFFSET, 0L)
                .where(CONSUMER_OFFSETS.CONSUMER.eq(consumer)).execute();
    }

    /** Sends what is new in the outbox and lets the handler consume everything it has not. */
    public void deliverTo(EventHandler handler) {
        relay();
        try (EventConsumer consumer = new EventConsumer(handler, () -> connection(handler.topics()), dsl,
                transactions, clock)) {
            while (consumer.pollOnce(Duration.ZERO) > 0) {
                // until nothing is left
            }
        }
    }

    private void relay() {
        for (Record event : dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_TYPE.in(Topics.aggregateTypes()))
                .orderBy(OUTBOX_EVENTS.SEQ)
                .fetch()) {
            String id = event.get(OUTBOX_EVENTS.ID);
            if (sent.add(id)) {
                String topic = Topics.forAggregateType(event.get(OUTBOX_EVENTS.AGGREGATE_TYPE));
                var log = topics.computeIfAbsent(topic, name -> new ArrayList<>());
                log.add(new ConsumerRecord<>(topic, 0, log.size(), event.get(OUTBOX_EVENTS.AGGREGATE_ID),
                        envelopes.render(id, event.get(OUTBOX_EVENTS.TYPE), event.get(OUTBOX_EVENTS.API_OBJECT).data(),
                                event.get(OUTBOX_EVENTS.OCCURRED_AT).toInstant(), ApiVersion.LATEST)));
            }
        }
    }

    private Consumer<String, byte[]> connection(Set<String> names) {
        MockConsumer<String, byte[]> connection = new MockConsumer<>("none") {
            private boolean delivered;

            @Override
            public synchronized ConsumerRecords<String, byte[]> poll(Duration timeout) {
                if (!delivered) {
                    delivered = true;
                    names.forEach(name -> log(name).forEach(this::addRecord));
                }
                return super.poll(timeout);
            }

            @Override
            public synchronized Map<TopicPartition, Long> endOffsets(Collection<TopicPartition> partitions) {
                Map<TopicPartition, Long> ends = new HashMap<>();
                partitions.forEach(partition -> ends.put(partition, (long) log(partition.topic()).size()));
                return ends;
            }
        };
        Node node = new Node(0, "localhost", 9092);
        Map<TopicPartition, Long> beginnings = new HashMap<>();
        for (String name : names) {
            connection.updatePartitions(name, List.of(new PartitionInfo(name, 0, node, new Node[] {node},
                    new Node[] {node})));
            beginnings.put(new TopicPartition(name, 0), 0L);
        }
        connection.updateBeginningOffsets(beginnings);
        return connection;
    }

    private List<ConsumerRecord<String, byte[]>> log(String topic) {
        return topics.getOrDefault(topic, List.of());
    }
}
