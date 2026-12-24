package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_BROKER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WORKER_CURSORS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The relay's rules against real PostgreSQL and a broker that confirms exactly what a test tells it
 * to. {@link BrokerKillMidBatchIT} repeats the important ones with a real broker.
 */
class BrokerRelayIT extends PostgresIT {

    private static final Duration LONG = Duration.ofMinutes(10);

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

    private final FakeBroker broker = new FakeBroker();
    private MerchantId merchant;

    @BeforeEach
    void startWithNothingToSend() {
        merchant = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", merchant.value(), "broker-relay-it");
        BrokerRelay relay = relay(100, LONG);
        while (relay.relayBatch() > 0) {
            // the database is shared, and other tests leave events behind
        }
        broker.received.clear();
        broker.rounds.clear();
    }

    @Test
    void theMessageIsTheWebhookEnvelopeKeyedByTheAggregate() {
        String intent = publish("payment_intent.succeeded", "payment_intent", ids.next("pi"));
        String refund = publish("refund.created", "refund", ids.next("re"));
        String payout = publish("payout.paid", "payout", ids.next("po"));

        relay(100, LONG).relayBatch();

        assertEquals(List.of(intent, refund, payout), broker.receivedIds());
        assertEquals(List.of("ledgerline.payments.v1", "ledgerline.payments.v1", "ledgerline.payouts.v1"),
                broker.received.stream().map(Message::topic).toList());
        for (Message message : broker.received) {
            Record event = event(message.id());
            assertEquals(event.get(OUTBOX_EVENTS.AGGREGATE_ID), message.key());
            assertArrayEquals(envelopes.render(message.id(), event.get(OUTBOX_EVENTS.TYPE),
                    event.get(OUTBOX_EVENTS.API_OBJECT).data(), event.get(OUTBOX_EVENTS.OCCURRED_AT).toInstant(),
                    ApiVersion.LATEST), message.body());
        }
    }

    @Test
    void anEventWithoutATopicIsNotSentAndDoesNotHoldUpOthers() {
        publish("endpoint.disabled", "webhook_endpoint", ids.next("whe"));
        String payout = publish("payout.paid", "payout", ids.next("po"));

        assertEquals(1, relay(1, LONG).relayBatch());

        assertEquals(List.of(payout), broker.receivedIds());
    }

    @Test
    void aConfirmedEventIsRecordedWithItsPlaceAndNotSentAgain() {
        String event = publish("payout.paid", "payout", ids.next("po"));
        BrokerRelay relay = relay(100, LONG);

        assertEquals(1, relay.relayBatch());
        assertEquals(0, relay.relayBatch());

        assertEquals(List.of(event), broker.receivedIds());
        Record place = dsl.selectFrom(OUTBOX_BROKER_OFFSETS).where(OUTBOX_BROKER_OFFSETS.EVENT_ID.eq(event)).fetchOne();
        assertEquals("ledgerline.payouts.v1", place.get(OUTBOX_BROKER_OFFSETS.TOPIC));
        assertEquals(FakeBroker.PARTITION, place.get(OUTBOX_BROKER_OFFSETS.PARTITION_NO));
        assertEquals(broker.offsetOf(event), place.get(OUTBOX_BROKER_OFFSETS.RECORD_OFFSET));
    }

    @Test
    void anUnconfirmedEventIsNotRecordedAndComesFirstNextTime() {
        String refused = publish("payout.created", "payout", ids.next("po"));
        String accepted = publish("payout.created", "payout", ids.next("po"));
        BrokerRelay relay = relay(100, LONG);
        broker.refuse.add(refused);

        BrokerRelayException failure = assertThrows(BrokerRelayException.class, relay::relayBatch);

        assertEquals("the broker did not confirm 1 event(s)", failure.getMessage());
        assertEquals(Set.of(accepted), recorded(refused, accepted));

        broker.refuse.clear();
        broker.received.clear();
        assertEquals(1, relay.relayBatch());
        assertEquals(List.of(refused), broker.receivedIds());
    }

    @Test
    void aLaterEventOfAKeyWaitsUntilTheEarlierOneIsConfirmed() {
        String key = ids.next("po");
        String first = publish("payout.created", "payout", key);
        String second = publish("payout.in_transit", "payout", key);
        String third = publish("payout.paid", "payout", key);
        BrokerRelay relay = relay(100, LONG);
        broker.refuse.add(first);

        assertThrows(BrokerRelayException.class, relay::relayBatch);
        assertEquals(List.of(), broker.receivedIds(), "nothing of the key may overtake its first event");

        broker.refuse.clear();
        relay.relayBatch();

        assertEquals(List.of(first, second, third), broker.receivedIds());
        assertTrue(broker.rounds.stream().allMatch(round -> new HashSet<>(round).size() == round.size()),
                "no round may hold two events of one key: " + broker.rounds);
    }

    @Test
    void aCrashBeforeRecordingSendsTheEventAgain() {
        String event = publish("payout.paid", "payout", ids.next("po"));
        BrokerRelay relay = relay(100, LONG);
        broker.crashAfterStoring = true;

        assertThrows(IllegalStateException.class, relay::relayBatch);
        assertEquals(Set.of(), recorded(event));

        broker.crashAfterStoring = false;
        assertEquals(1, relay.relayBatch());
        assertEquals(List.of(event, event), broker.receivedIds(), "twice is allowed, never is not");
    }

    @Test
    void anEventThatCommitsAfterALaterOneWasSentIsStillSent() throws Exception {
        CountDownLatch numberTaken = new CountDownLatch(1);
        CountDownLatch mayCommit = new CountDownLatch(1);
        BrokerRelay relay = relay(100, LONG);
        String lateKey = ids.next("po");
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            Future<?> late = other.submit(() -> transactions.inTransaction(() -> {
                publisher.publish(domainEvent("payout.paid", "payout", lateKey));
                numberTaken.countDown();
                awaitUninterrupted(mayCommit);
            }));
            assertTrue(numberTaken.await(30, TimeUnit.SECONDS));
            String early = publish("payout.paid", "payout", ids.next("po"));

            relay.relayBatch();
            relay.relayBatch();
            assertEquals(List.of(early), broker.receivedIds());

            mayCommit.countDown();
            late.get(30, TimeUnit.SECONDS);
        }
        relay.relayBatch();

        assertEquals(lateKey, broker.received.getLast().key());
        assertTrue(event(broker.received.getLast().id()).get(OUTBOX_EVENTS.SEQ)
                < event(broker.received.getFirst().id()).get(OUTBOX_EVENTS.SEQ), "the late event has the lower number");
    }

    @Test
    void theCursorMovesOnlyOverSettledAndSentEvents() {
        String refused = publish("payout.paid", "payout", ids.next("po"));
        BrokerRelay relay = relay(100, Duration.ZERO);
        broker.refuse.add(refused);
        long before = cursor();

        assertThrows(BrokerRelayException.class, relay::relayBatch);
        assertThrows(BrokerRelayException.class, relay::relayBatch);
        assertEquals(before, cursor(), "an unsent event keeps the cursor where it is");

        broker.refuse.clear();
        relay.relayBatch();
        relay.relayBatch();
        long seq = event(refused).get(OUTBOX_EVENTS.SEQ);
        assertTrue(cursor() >= seq, "cursor " + cursor() + " must have passed " + seq);

        String next = publish("payout.paid", "payout", ids.next("po"));
        broker.received.clear();
        relay.relayBatch();
        assertEquals(List.of(next), broker.receivedIds(), "a moved cursor must not skip new events");
    }

    @Test
    void onlyOneInstanceRelaysAtATime() throws Exception {
        String event = publish("payout.paid", "payout", ids.next("po"));
        BrokerRelay relay = relay(100, LONG);
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch mayFinish = new CountDownLatch(1);
        BrokerRelay slow = relay(100, LONG, messages -> {
            sending.countDown();
            awaitUninterrupted(mayFinish);
            return broker.send(messages);
        });
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            Future<Integer> first = other.submit(slow::relayBatch);
            assertTrue(sending.await(30, TimeUnit.SECONDS));

            assertEquals(0, relay.relayBatch());

            mayFinish.countDown();
            assertEquals(1, first.get(30, TimeUnit.SECONDS));
        }
        assertEquals(List.of(event), broker.receivedIds());
        assertEquals(0, relay.relayBatch(), "the lock is free again and nothing is left");
    }

    @Test
    void noTransactionIsOpenWhileTheBrokerIsCalled() {
        publish("payout.paid", "payout", ids.next("po"));
        List<Integer> open = new ArrayList<>();
        BrokerRelay relay = relay(100, LONG, messages -> {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                    var rows = statement.executeQuery("select count(*) from pg_stat_activity where usename = current_user "
                            + "and state like 'idle in transaction%'")) {
                rows.next();
                open.add(rows.getInt(1));
            } catch (java.sql.SQLException failure) {
                throw new IllegalStateException(failure);
            }
            return broker.send(messages);
        });

        relay.relayBatch();

        assertEquals(List.of(0), open);
    }

    private BrokerRelay relay(int batchSize, Duration settleTime) {
        return relay(batchSize, settleTime, broker);
    }

    private BrokerRelay relay(int batchSize, Duration settleTime, BrokerSender sender) {
        return new BrokerRelay(dsl, dataSource, transactions, sender, envelopes, clock,
                new OutboxProperties(OutboxMode.BOTH, new OutboxProperties.Relay(true, batchSize, 100)),
                new StreamingProperties("unused:9092", 1, Duration.ofSeconds(5), settleTime));
    }

    private DomainEvent domainEvent(String type, String aggregateType, String aggregateId) {
        return new DomainEvent(type, aggregateType, aggregateId, merchant, Map.of("id", aggregateId), clock.instant());
    }

    /** Publishes in a transaction of its own and returns the event's id. */
    private String publish(String type, String aggregateType, String aggregateId) {
        transactions.inTransaction(() -> publisher.publish(domainEvent(type, aggregateType, aggregateId)));
        return dsl.select(OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(aggregateId).and(OUTBOX_EVENTS.TYPE.eq(type)))
                .fetchSingle(OUTBOX_EVENTS.ID);
    }

    private Record event(String id) {
        return dsl.selectFrom(OUTBOX_EVENTS).where(OUTBOX_EVENTS.ID.eq(id)).fetchSingle();
    }

    private Set<String> recorded(String... eventIds) {
        return dsl.select(OUTBOX_BROKER_OFFSETS.EVENT_ID).from(OUTBOX_BROKER_OFFSETS)
                .where(OUTBOX_BROKER_OFFSETS.EVENT_ID.in(eventIds))
                .fetchSet(OUTBOX_BROKER_OFFSETS.EVENT_ID);
    }

    private long cursor() {
        String cursor = dsl.select(WORKER_CURSORS.CURSOR).from(WORKER_CURSORS)
                .where(WORKER_CURSORS.NAME.eq(BrokerRelay.CURSOR_NAME)).fetchOne(WORKER_CURSORS.CURSOR);
        return cursor == null ? 0 : Long.parseLong(cursor);
    }

    private static void awaitUninterrupted(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("waited too long");
            }
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    /** Stores and confirms everything it isn't told to refuse. */
    private static final class FakeBroker implements BrokerSender {

        static final int PARTITION = 2;

        final List<Message> received = new ArrayList<>();
        /** The keys of every call. */
        final List<List<String>> rounds = new ArrayList<>();
        final Set<String> refuse = new HashSet<>();
        boolean crashAfterStoring;

        @Override
        public Outcome send(List<Message> messages) {
            rounds.add(messages.stream().map(Message::key).toList());
            List<Confirmed> confirmed = new ArrayList<>();
            for (Message message : messages) {
                if (!refuse.contains(message.id())) {
                    received.add(message);
                    confirmed.add(new Confirmed(message, PARTITION, received.size() - 1L));
                }
            }
            if (crashAfterStoring) {
                throw new IllegalStateException("the relay died before it could record anything");
            }
            return new Outcome(confirmed, confirmed.size() == messages.size()
                    ? Optional.empty()
                    : Optional.of(new IllegalStateException("refused")));
        }

        List<String> receivedIds() {
            return received.stream().map(Message::id).toList();
        }

        long offsetOf(String eventId) {
            return receivedIds().indexOf(eventId);
        }
    }
}
