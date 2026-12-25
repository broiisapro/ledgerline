package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.RM_MERCHANT_DAILY_SUMMARY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.streaming.BrokerSender.Message;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The consumers against a real broker: they wait for a topic that doesn't exist yet, two instances
 * share the work, and a stop and a broker crash in between neither lose nor repeat an event.
 *
 * <p>Run it with {@code -Pledgerline.streaming=true}.
 */
@Tag("streaming")
class EventConsumersBrokerIT extends PostgresIT {

    private static final int EVENTS = 600;

    @Autowired
    private DSLContext dsl;
    @Autowired
    private TransactionHelper transactions;
    @Autowired
    private IdGenerator ids;
    @Autowired
    private Clock clock;

    @Test
    void everyEventCountsOnceAcrossRestartsAndInstances() throws Exception {
        try (RedpandaBroker broker = new RedpandaBroker().start()) {
            StreamingProperties settings = new StreamingProperties(broker.bootstrapServers(), 3,
                    Duration.ofSeconds(5), Duration.ofMinutes(10));
            CountingHandler handler = new CountingHandler(ids.next("test"));
            EventConsumers first = consumers(handler, settings);
            EventConsumers second = consumers(handler, settings);
            KafkaBrokerSender sender = new KafkaBrokerSender(settings);
            try {
                first.start();
                Thread.sleep(500);
                List<Message> messages = messages();
                send(sender, messages.subList(0, 200));
                await(handler, count -> count > 0);
                first.stop();

                second.start();
                first.start();
                send(sender, messages.subList(200, 400));
                // sent again, as a relay does that died before it could record them
                send(sender, messages.subList(100, 300));
                await(handler, count -> count >= 300);
                broker.kill();
                broker.restart();
                send(sender, messages.subList(400, EVENTS));

                await(handler, count -> count >= EVENTS);
                Thread.sleep(1_000);
                assertEquals(EVENTS, handler.count());

                // from the first message again, while the two instances keep running
                transactions.inTransaction(() -> {
                    OutboxLog.rewind(dsl, handler.consumer());
                    handler.clear();
                    first.catchUp(handler);
                    assertEquals(EVENTS, handler.count());
                });
                send(sender, messages.subList(500, EVENTS));
                Thread.sleep(2_000);
                assertEquals(EVENTS, handler.count(), "repeats after starting again");
            } finally {
                first.stop();
                second.stop();
                sender.close();
            }
        }
    }

    /**
     * A frozen broker keeps its connections open and answers nothing, unlike a killed one. The client
     * gives up on it after a few seconds and has to read on where it was when the broker is back.
     */
    @Test
    void aBrokerThatStopsAnsweringForAWhileIsReadOn() throws Exception {
        try (RedpandaBroker broker = new RedpandaBroker().start()) {
            StreamingProperties settings = new StreamingProperties(broker.bootstrapServers(), 3,
                    Duration.ofSeconds(5), Duration.ofMinutes(10));
            CountingHandler handler = new CountingHandler(ids.next("test"));
            EventConsumers consumers = consumers(handler, settings);
            KafkaBrokerSender sender = new KafkaBrokerSender(settings);
            try {
                List<Message> messages = messages();
                send(sender, messages.subList(0, 200));
                consumers.start();
                await(handler, count -> count >= 200);

                broker.freeze();
                Thread.sleep(12_000);
                broker.thaw();
                // in two parts, because the first answer after the outage can still be a good one
                send(sender, messages.subList(200, 300));
                await(handler, count -> count > 200);
                send(sender, messages.subList(300, 400));

                await(handler, count -> count >= 400);
                assertEquals(400, handler.count());
            } finally {
                consumers.stop();
                sender.close();
            }
        }
    }

    private EventConsumers consumers(EventHandler handler, StreamingProperties settings) {
        return new EventConsumers(true, List.of(handler), settings, dsl, transactions, clock);
    }

    private List<Message> messages() {
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < EVENTS; i++) {
            String id = ids.next("evt");
            String body = """
                    {"id":"%s","type":"payout.paid","created":"2026-10-17T12:00:00Z","data":{"object":{}}}"""
                    .formatted(id);
            messages.add(new Message(id, Topics.PAYOUTS, "key-" + i % 20, body.getBytes(StandardCharsets.UTF_8)));
        }
        return messages;
    }

    /** Until the broker has confirmed all of them; it may just have been restarted. */
    private static void send(BrokerSender sender, List<Message> messages) {
        List<Message> open = new ArrayList<>(messages);
        for (int attempt = 0; attempt < 20 && !open.isEmpty(); attempt++) {
            sender.send(open).confirmed().forEach(confirmed -> open.remove(confirmed.message()));
        }
        assertTrue(open.isEmpty(), open.size() + " messages were not confirmed");
    }

    private static void await(CountingHandler handler, IntPredicate enough) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos();
        while (!enough.test(handler.count())) {
            assertTrue(System.nanoTime() < deadline, "stuck at " + handler.count());
            Thread.sleep(50);
        }
    }

    /** Adds one to a row of its own for every event. */
    private final class CountingHandler implements EventHandler {

        private final String name;

        CountingHandler(String name) {
            this.name = name;
        }

        @Override
        public String consumer() {
            return name;
        }

        @Override
        public Set<String> topics() {
            return Set.of(Topics.PAYOUTS);
        }

        @Override
        public void apply(ConsumedEvent event) {
            dsl.insertInto(RM_MERCHANT_DAILY_SUMMARY)
                    .columns(RM_MERCHANT_DAILY_SUMMARY.MERCHANT_ID, RM_MERCHANT_DAILY_SUMMARY.SUMMARY_DATE,
                            RM_MERCHANT_DAILY_SUMMARY.CURRENCY, RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT,
                            RM_MERCHANT_DAILY_SUMMARY.UPDATED_AT)
                    .values(name, LocalDate.of(2026, 10, 17), "CAD", 1, OffsetDateTime.parse("2026-10-17T12:00:00Z"))
                    .onConflict(RM_MERCHANT_DAILY_SUMMARY.MERCHANT_ID, RM_MERCHANT_DAILY_SUMMARY.SUMMARY_DATE,
                            RM_MERCHANT_DAILY_SUMMARY.CURRENCY)
                    .doUpdate()
                    .set(RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT, RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT.plus(1))
                    .execute();
        }

        void clear() {
            dsl.deleteFrom(RM_MERCHANT_DAILY_SUMMARY).where(RM_MERCHANT_DAILY_SUMMARY.MERCHANT_ID.eq(name)).execute();
        }

        int count() {
            Integer count = dsl.select(RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT).from(RM_MERCHANT_DAILY_SUMMARY)
                    .where(RM_MERCHANT_DAILY_SUMMARY.MERCHANT_ID.eq(name))
                    .fetchOne(RM_MERCHANT_DAILY_SUMMARY.PAYMENTS_COUNT);
            return count == null ? 0 : count;
        }
    }
}
