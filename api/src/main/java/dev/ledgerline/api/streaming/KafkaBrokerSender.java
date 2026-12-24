package dev.ledgerline.api.streaming;

import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.stereotype.Component;

/**
 * The producer. A message counts as confirmed only when every in-sync replica has it
 * ({@code acks=all}), and the client's own retries neither repeat nor reorder messages
 * ({@code enable.idempotence=true}).
 *
 * <p>It connects on the first message, so the application starts without a broker, and it starts
 * over with a new connection after a failure.
 */
@Component
class KafkaBrokerSender implements BrokerSender {

    private final StreamingProperties properties;
    private volatile Producer<String, byte[]> producer;

    KafkaBrokerSender(StreamingProperties properties) {
        this.properties = properties;
    }

    @Override
    public synchronized Outcome send(List<Message> messages) {
        List<Confirmed> confirmed = new ArrayList<>(messages.size());
        Exception failure = null;
        try {
            Producer<String, byte[]> connected = connected();
            List<Future<RecordMetadata>> results = new ArrayList<>(messages.size());
            for (Message message : messages) {
                Future<RecordMetadata> result =
                        connected.send(new ProducerRecord<>(message.topic(), message.key(), message.body()));
                results.add(result);
                if (timedOut(result)) {
                    // the client waited in vain for the broker, and would again for every other message
                    break;
                }
            }
            connected.flush();
            for (int i = 0; i < results.size(); i++) {
                try {
                    RecordMetadata place = results.get(i).get();
                    confirmed.add(new Confirmed(messages.get(i), place.partition(), place.offset()));
                } catch (ExecutionException refused) {
                    failure = refused.getCause() instanceof Exception cause ? cause : refused;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failure = interrupted;
        } catch (KafkaException unavailable) {
            failure = unavailable;
        }
        if (failure != null) {
            disconnect();
        }
        return new Outcome(List.copyOf(confirmed), Optional.ofNullable(failure));
    }

    /** True when the message was not even accepted for sending in time. */
    private static boolean timedOut(Future<RecordMetadata> result) {
        return result.state() == Future.State.FAILED && result.exceptionNow() instanceof TimeoutException;
    }

    private Producer<String, byte[]> connected() throws InterruptedException {
        if (producer == null) {
            createTopics();
            producer = new KafkaProducer<>(producerSettings(), new StringSerializer(), new ByteArraySerializer());
        }
        return producer;
    }

    /**
     * Creates the topics that are missing. They keep every message, because a read model is rebuilt
     * from the first one.
     */
    private void createTopics() throws InterruptedException {
        List<NewTopic> topics = Topics.ALL.stream()
                .map(name -> new NewTopic(name, Optional.of(properties.partitions()), Optional.empty())
                        .configs(Map.of(TopicConfig.RETENTION_MS_CONFIG, "-1",
                                TopicConfig.RETENTION_BYTES_CONFIG, "-1",
                                TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE)))
                .toList();
        int timeout = Math.toIntExact(properties.deliveryTimeout().toMillis());
        try (Admin admin = Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, properties.bootstrapServers(),
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, timeout / 2,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, timeout))) {
            for (Future<Void> created : admin.createTopics(topics).values().values()) {
                try {
                    created.get();
                } catch (ExecutionException refused) {
                    if (!(refused.getCause() instanceof TopicExistsException)) {
                        throw new KafkaException("the topics could not be created", refused.getCause());
                    }
                }
            }
        }
    }

    private Map<String, Object> producerSettings() {
        int timeout = Math.toIntExact(properties.deliveryTimeout().toMillis());
        return Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.bootstrapServers(),
                ProducerConfig.CLIENT_ID_CONFIG, "ledgerline-relay",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true,
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.LINGER_MS_CONFIG, 0,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, timeout / 2,
                ProducerConfig.MAX_BLOCK_MS_CONFIG, (long) timeout,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, timeout);
    }

    private void disconnect() {
        Producer<String, byte[]> current = producer;
        producer = null;
        if (current != null) {
            current.close(Duration.ZERO);
        }
    }

    /** Doesn't wait for a send in progress; closing the producer is what ends it. */
    @PreDestroy
    void close() {
        disconnect();
    }
}
