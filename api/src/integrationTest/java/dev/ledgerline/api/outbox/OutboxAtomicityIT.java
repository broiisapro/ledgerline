package dev.ledgerline.api.outbox;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.DatabaseInstants;
import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.webhooks.WebhookSecretCipher;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * FR-1.19's two guarantees against real PostgreSQL: a rolled-back business transaction leaves no
 * event, and a committed one is relayed exactly once even when two relays run at the same time or
 * when a relay crashes mid-batch. The poll worker is off; every batch is a direct call.
 */
@TestPropertySource(properties = {
        "ledgerline.outbox.relay.batch-size=1"
})
class OutboxAtomicityIT extends PostgresIT {

    /**
     * The clock every Linux CI run has and macOS does not: microsecond storage resolution with a
     * nanosecond tail. It makes the comparison below fail on a Mac the way it failed on the hosted
     * runner instead of only after the code moves to Linux.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class NanosecondClockConfiguration {

        @Bean
        @Primary
        Clock nanosecondClock() {
            return Clock.fixed(Instant.parse("2026-10-17T00:00:00.123456789Z"), ZoneOffset.UTC);
        }
    }

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String SUCCEEDED = "payment_intent.succeeded";

    @Autowired
    private EventPublisher publisher;

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private Clock clock;

    @Autowired
    private TransactionHelper transactions;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private WebhookSecretCipher cipher;

    private MerchantId merchant;

    @BeforeEach
    void createMerchant() {
        merchant = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", merchant.value(), "outbox-it");
        // the relay is global; drain whatever an earlier test left unrelayed so each test's own
        // event is the only one a batch of one (batch-size=1 below) can claim
        while (relay.relayBatch() > 0) {
            // keep draining
        }
    }

    @Test
    void publishWithoutATransactionThrows() {
        DomainEvent event = event(SUCCEEDED);

        assertThrows(IllegalTransactionStateException.class, () -> publisher.publish(event));
        assertEquals(0, eventRows(event.aggregateId()), "an orphan event must never be written");
    }

    @Test
    void publishWritesTheEventRowWithAnEvtIdAndTheCanonicalObject() {
        DomainEvent event = event(SUCCEEDED);

        transactions.inTransaction(() -> publisher.publish(event));

        Record row = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(event.aggregateId()))
                .fetchOne();
        assertNotNull(row);
        assertTrue(row.get(OUTBOX_EVENTS.ID).startsWith("evt_"));
        assertEquals(merchant.value(), row.get(OUTBOX_EVENTS.MERCHANT_ID));
        assertEquals(event.type(), row.get(OUTBOX_EVENTS.TYPE));
        assertEquals(event.aggregateType(), row.get(OUTBOX_EVENTS.AGGREGATE_TYPE));
        assertEquals(DatabaseInstants.roundToMicros(event.occurredAt()),
                row.get(OUTBOX_EVENTS.OCCURRED_AT).toInstant(),
                "the row keeps the event's instant at PostgreSQL's microsecond precision");
        assertNull(row.get(OUTBOX_EVENTS.RELAYED_AT));
        Map<String, Object> stored = JSON.readValue(row.get(OUTBOX_EVENTS.API_OBJECT).data(),
                new TypeReference<Map<String, Object>>() {
                });
        assertEquals(event.canonicalObject(), stored);
    }

    @Test
    void rollbackLeavesNoEventAndCommitLosesNone() {
        DomainEvent rolledBack = event(SUCCEEDED);
        assertThrows(IllegalStateException.class, () -> transactions.inTransaction(() -> {
            publisher.publish(rolledBack);
            throw new IllegalStateException("the business effect failed after publishing");
        }));

        assertEquals(0, eventRows(rolledBack.aggregateId()), "a rolled-back effect must leave no event");

        String endpoint = activeEndpoint(SUCCEEDED);
        DomainEvent committed = event(SUCCEEDED);
        transactions.inTransaction(() -> publisher.publish(committed));

        assertEquals(1, eventRows(committed.aggregateId()));

        relay.relayBatch();
        assertEquals(1, deliveriesFor(committed), "the committed event is relayed to the subscribed endpoint");
        relay.relayBatch();
        assertEquals(1, deliveriesFor(committed), "relaying twice must not duplicate the delivery");
        assertEquals(1, deliveriesForEndpoint(committed, endpoint));
        assertNotNull(relayedAt(committed));
    }

    @Test
    void twoConcurrentRelaysFanOutEachEventExactlyOnce() throws Exception {
        int events = 6;
        List<DomainEvent> published = new ArrayList<>();
        activeEndpoint(SUCCEEDED);
        for (int i = 0; i < events; i++) {
            DomainEvent event = event(SUCCEEDED);
            published.add(event);
            transactions.inTransaction(() -> publisher.publish(event));
        }

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> drain = () -> {
                start.await();
                int relayed = 0;
                int batch;
                do {
                    batch = relay.relayBatch();
                    relayed += batch;
                } while (batch > 0);
                return relayed;
            };
            List<Future<Integer>> futures = List.of(pool.submit(drain), pool.submit(drain));
            start.countDown();
            int totalRelayed = 0;
            for (Future<Integer> future : futures) {
                totalRelayed += future.get(60, TimeUnit.SECONDS);
            }

            assertEquals(events, totalRelayed, "every event is relayed exactly once across both relays");
            for (DomainEvent event : published) {
                assertEquals(1, deliveriesFor(event), "duplicate fan-out for " + event.aggregateId());
            }
            assertEquals(0, pendingEvents(), "the concurrent runs left nothing unrelayed");
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void aRelayThatCrashesMidBatchLosesNothingAndDuplicatesNothing() {
        activeEndpoint(SUCCEEDED);
        DomainEvent event = event(SUCCEEDED);
        transactions.inTransaction(() -> publisher.publish(event));

        assertThrows(IllegalStateException.class, () -> transactions.inTransaction(() -> {
            relay.relayBatch();
            throw new IllegalStateException("the relay crashed before committing the batch");
        }));

        assertEquals(1, eventRows(event.aggregateId()), "the event survives the crashed relay");
        assertNull(relayedAt(event), "the crashed relay must not claim the event");
        assertEquals(0, deliveriesFor(event), "the crashed relay must leave no deliveries");

        relay.relayBatch();

        assertEquals(1, deliveriesFor(event));
        assertNotNull(relayedAt(event));
        relay.relayBatch();
        assertEquals(1, deliveriesFor(event));
    }

    @Test
    void onlyActiveEndpointsSubscribedToTheTypeReceiveDeliveries() {
        activeEndpoint(SUCCEEDED);
        activeEndpoint("refund.succeeded");
        disabledEndpoint(SUCCEEDED);
        MerchantId otherMerchant = ids.merchantId();
        jdbc.update("insert into merchants (id, name) values (?, ?)", otherMerchant.value(), "outbox-it-other");
        endpoint(otherMerchant, "active", SUCCEEDED);

        DomainEvent event = event(SUCCEEDED);
        transactions.inTransaction(() -> publisher.publish(event));
        relay.relayBatch();

        assertEquals(1, deliveriesFor(event), "only the active, subscribed endpoint gets a delivery");
    }

    @Test
    void aDeliveryIsDatedByTheApplicationsClock() {
        activeEndpoint(SUCCEEDED);
        DomainEvent event = event(SUCCEEDED);
        transactions.inTransaction(() -> publisher.publish(event));

        relay.relayBatch();

        Instant createdAt = dsl.select(WEBHOOK_DELIVERIES.CREATED_AT).from(WEBHOOK_DELIVERIES)
                .where(WEBHOOK_DELIVERIES.EVENT_ID.eq(eventId(event)))
                .fetchSingle(WEBHOOK_DELIVERIES.CREATED_AT).toInstant();
        assertEquals(DatabaseInstants.roundToMicros(clock.instant()), createdAt,
                "the database's own time is a different one while the clock is simulated");
    }

    @Test
    void anEventWithoutEndpointsIsStillMarkedRelayed() {
        DomainEvent event = event(SUCCEEDED);
        transactions.inTransaction(() -> publisher.publish(event));

        relay.relayBatch();

        assertNotNull(relayedAt(event), "an event with no subscribers must not be relayed forever");
        assertEquals(0, deliveriesFor(event));
    }

    @Test
    void theRelayRecordsTheOutboxLagMetric() {
        DomainEvent event = event(SUCCEEDED);
        transactions.inTransaction(() -> publisher.publish(event));

        relay.relayBatch();

        Timer timer = metrics.get("ledgerline.outbox.lag").timer();
        assertNotNull(timer, "ledgerline.outbox.lag.seconds must be registered");
        assertTrue(timer.count() >= 1, "relaying a batch must record its lag");
    }

    private DomainEvent event(String type) {
        String aggregateId = ids.next("pi");
        return new DomainEvent(type, "payment_intent", aggregateId, merchant,
                Map.of("id", aggregateId, "amount_minor", 1000, "state", "succeeded"),
                clock.instant());
    }

    private String activeEndpoint(String... subscribedTypes) {
        return endpoint(merchant, "active", subscribedTypes);
    }

    private String disabledEndpoint(String... subscribedTypes) {
        return endpoint(merchant, "disabled", subscribedTypes);
    }

    private String endpoint(MerchantId owner, String status, String... subscribedTypes) {
        String id = ids.next("whe");
        dsl.insertInto(WEBHOOK_ENDPOINTS)
                .columns(WEBHOOK_ENDPOINTS.ID, WEBHOOK_ENDPOINTS.MERCHANT_ID, WEBHOOK_ENDPOINTS.URL,
                        WEBHOOK_ENDPOINTS.ENABLED_EVENTS, WEBHOOK_ENDPOINTS.STATUS, WEBHOOK_ENDPOINTS.SECRET_ENC)
                .values(id, owner.value(), "https://merchant.example.test/hooks/" + id,
                        subscribedTypes, status,
                        // a real one: the database is shared, and another test may dispatch the delivery
                        cipher.encrypt(new byte[] {1, 2, 3}))
                .execute();
        return id;
    }

    private int eventRows(String aggregateId) {
        return dsl.fetchCount(OUTBOX_EVENTS, OUTBOX_EVENTS.AGGREGATE_ID.eq(aggregateId));
    }

    private int pendingEvents() {
        return dsl.fetchCount(OUTBOX_EVENTS, OUTBOX_EVENTS.RELAYED_AT.isNull()
                .and(OUTBOX_EVENTS.MERCHANT_ID.eq(merchant.value())));
    }

    private int deliveriesFor(DomainEvent event) {
        return dsl.fetchCount(WEBHOOK_DELIVERIES,
                WEBHOOK_DELIVERIES.EVENT_ID.eq(eventId(event)));
    }

    private int deliveriesForEndpoint(DomainEvent event, String endpointId) {
        return dsl.fetchCount(WEBHOOK_DELIVERIES,
                WEBHOOK_DELIVERIES.EVENT_ID.eq(eventId(event)).and(WEBHOOK_DELIVERIES.ENDPOINT_ID.eq(endpointId)));
    }

    private Instant relayedAt(DomainEvent event) {
        Record row = dsl.selectFrom(OUTBOX_EVENTS).where(OUTBOX_EVENTS.ID.eq(eventId(event))).fetchOne();
        assertNotNull(row, "the event row must exist");
        var relayedAt = row.get(OUTBOX_EVENTS.RELAYED_AT);
        return relayedAt == null ? null : relayedAt.toInstant();
    }

    private String eventId(DomainEvent event) {
        String id = dsl.select(OUTBOX_EVENTS.ID).from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_ID.eq(event.aggregateId()))
                .fetchOne(OUTBOX_EVENTS.ID);
        assertNotNull(id, "the event must have been published");
        return id;
    }
}
