package dev.ledgerline.api.streaming;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_BROKER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WORKER_CURSORS;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.outbox.OutboxProperties;
import dev.ledgerline.api.streaming.BrokerSender.Confirmed;
import dev.ledgerline.api.streaming.BrokerSender.Message;
import dev.ledgerline.api.streaming.BrokerSender.Outcome;
import dev.ledgerline.api.versioning.ApiVersion;
import dev.ledgerline.api.webhooks.WebhookEnvelopeRenderer;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;
import javax.sql.DataSource;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

/**
 * Publishes committed outbox events to the broker, oldest first, with the event's webhook envelope
 * as the body and its aggregate id as the key.
 *
 * <p><b>Nothing is lost.</b> An event is recorded in {@code outbox_broker_offsets} only after the
 * broker has confirmed it. A crash between the two sends it again, so a consumer can see an event
 * twice and has to ignore the ids it knows.
 *
 * <p><b>Nothing is reordered within a key.</b> A batch is sent in rounds with at most one event per
 * key, and a round starts only when everything before it is confirmed and recorded. An event is
 * therefore never on the broker before an older one of its key, whatever fails and however many
 * relays run: only a repeat can come late.
 *
 * <p>No database transaction is open while the broker is called.
 */
@Component
public class BrokerRelay {

    static final String CURSOR_NAME = "broker_relay_outbox";

    /** Any fixed number that no other advisory lock uses. */
    private static final long LOCK_KEY = 5_920_146_001L;

    private final DSLContext dsl;
    private final DataSource dataSource;
    private final TransactionHelper transactions;
    private final BrokerSender sender;
    private final WebhookEnvelopeRenderer envelopes;
    private final Clock clock;
    private final int batchSize;
    private final long settleNanos;

    /** The highest event number at some earlier moment, and that moment; see {@link #advanceCursor}. */
    private long candidate = -1;
    private long candidateSeenAt;

    BrokerRelay(DSLContext dsl, DataSource dataSource, TransactionHelper transactions, BrokerSender sender,
            WebhookEnvelopeRenderer envelopes, Clock clock, OutboxProperties outbox, StreamingProperties streaming) {
        this.dsl = dsl;
        this.dataSource = dataSource;
        this.transactions = transactions;
        this.sender = sender;
        this.envelopes = envelopes;
        this.clock = clock;
        this.batchSize = outbox.relay().batchSize();
        this.settleNanos = streaming.settleTime().toNanos();
    }

    /**
     * Sends at most one batch.
     *
     * @return how many events were confirmed; 0 also when another instance is relaying
     * @throws BrokerRelayException when the broker did not confirm everything. What it did confirm is
     *         recorded, and the next call continues with the oldest event that is not.
     */
    public synchronized int relayBatch() {
        return whileNoOtherInstanceRelays(() -> {
            long cursor = cursor();
            List<Record> events = unsent(cursor);
            for (List<Message> round : rounds(events)) {
                Outcome outcome = sender.send(round);
                record(outcome.confirmed());
                if (outcome.confirmed().size() < round.size()) {
                    throw new BrokerRelayException(round.size() - outcome.confirmed().size(),
                            outcome.failure().orElse(null));
                }
            }
            if (events.size() < batchSize) {
                advanceCursor(cursor);
            }
            return events.size();
        });
    }

    private List<Record> unsent(long cursor) {
        return dsl.select(OUTBOX_EVENTS.ID, OUTBOX_EVENTS.TYPE, OUTBOX_EVENTS.AGGREGATE_TYPE,
                        OUTBOX_EVENTS.AGGREGATE_ID, OUTBOX_EVENTS.API_OBJECT, OUTBOX_EVENTS.OCCURRED_AT)
                .from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.SEQ.gt(cursor).and(isUnsent()))
                .orderBy(OUTBOX_EVENTS.SEQ)
                .limit(batchSize)
                .fetch(row -> (Record) row);
    }

    private static Condition isUnsent() {
        return OUTBOX_EVENTS.AGGREGATE_TYPE.in(Topics.aggregateTypes())
                .and(DSL.notExists(DSL.selectOne().from(OUTBOX_BROKER_OFFSETS)
                        .where(OUTBOX_BROKER_OFFSETS.EVENT_ID.eq(OUTBOX_EVENTS.ID))));
    }

    /** The nth event of a key goes into the nth round. */
    private List<List<Message>> rounds(List<Record> events) {
        List<List<Message>> rounds = new ArrayList<>();
        Map<String, Integer> perKey = new HashMap<>();
        for (Record event : events) {
            Message message = message(event);
            int round = perKey.merge(message.key(), 1, Integer::sum) - 1;
            if (round == rounds.size()) {
                rounds.add(new ArrayList<>());
            }
            rounds.get(round).add(message);
        }
        return rounds;
    }

    private Message message(Record event) {
        String id = event.get(OUTBOX_EVENTS.ID);
        return new Message(id, Topics.forAggregateType(event.get(OUTBOX_EVENTS.AGGREGATE_TYPE)),
                event.get(OUTBOX_EVENTS.AGGREGATE_ID),
                envelopes.render(id, event.get(OUTBOX_EVENTS.TYPE), event.get(OUTBOX_EVENTS.API_OBJECT).data(),
                        event.get(OUTBOX_EVENTS.OCCURRED_AT).toInstant(), ApiVersion.LATEST));
    }

    private void record(List<Confirmed> confirmed) {
        if (confirmed.isEmpty()) {
            return;
        }
        OffsetDateTime now = now();
        transactions.inTransaction(() -> {
            for (Confirmed place : confirmed) {
                dsl.insertInto(OUTBOX_BROKER_OFFSETS)
                        .columns(OUTBOX_BROKER_OFFSETS.EVENT_ID, OUTBOX_BROKER_OFFSETS.TOPIC,
                                OUTBOX_BROKER_OFFSETS.PARTITION_NO, OUTBOX_BROKER_OFFSETS.RECORD_OFFSET,
                                OUTBOX_BROKER_OFFSETS.RELAYED_AT)
                        .values(place.message().id(), place.message().topic(), place.partition(), place.offset(), now)
                        // another instance sent it as well
                        .onConflictDoNothing()
                        .execute();
            }
        });
    }

    /**
     * Moves the point from which {@link #unsent} looks, so that a poll doesn't read the whole outbox.
     *
     * <p>An event number is taken before its transaction commits, so an event can appear below one
     * that is already sent. The cursor therefore only moves to a number that was the highest one a
     * settle time ago, and only when every event up to it is sent: whatever had a lower number then
     * has committed or rolled back since.
     */
    private void advanceCursor(long cursor) {
        long now = System.nanoTime();
        if (candidate >= 0) {
            if (now - candidateSeenAt < settleNanos) {
                return;
            }
            boolean allSent = !dsl.fetchExists(OUTBOX_EVENTS,
                    OUTBOX_EVENTS.SEQ.gt(cursor).and(OUTBOX_EVENTS.SEQ.le(candidate)).and(isUnsent()));
            if (!allSent) {
                return;
            }
            if (candidate > cursor) {
                saveCursor(candidate);
            }
        }
        Long highest = dsl.select(DSL.max(OUTBOX_EVENTS.SEQ)).from(OUTBOX_EVENTS).fetchOne(0, Long.class);
        candidate = highest == null ? -1 : highest;
        candidateSeenAt = now;
    }

    private long cursor() {
        String saved = dsl.select(WORKER_CURSORS.CURSOR).from(WORKER_CURSORS)
                .where(WORKER_CURSORS.NAME.eq(CURSOR_NAME))
                .fetchOne(WORKER_CURSORS.CURSOR);
        return saved == null ? 0 : Long.parseLong(saved);
    }

    private void saveCursor(long seq) {
        String value = Long.toString(seq);
        dsl.insertInto(WORKER_CURSORS)
                .columns(WORKER_CURSORS.NAME, WORKER_CURSORS.CURSOR, WORKER_CURSORS.UPDATED_AT)
                .values(CURSOR_NAME, value, now())
                .onConflict(WORKER_CURSORS.NAME)
                .doUpdate()
                .set(WORKER_CURSORS.CURSOR, value)
                .set(WORKER_CURSORS.UPDATED_AT, now())
                .execute();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /**
     * Two relays at once would be correct but send most events twice, so one relays and the others
     * skip their turn. The lock belongs to a database session, not to a transaction, and PostgreSQL
     * releases it when the session ends, for example because the instance died.
     */
    private int whileNoOtherInstanceRelays(IntSupplier work) {
        try (Connection session = dataSource.getConnection(); Statement statement = session.createStatement()) {
            try (ResultSet locked = statement.executeQuery("SELECT pg_try_advisory_lock(" + LOCK_KEY + ")")) {
                locked.next();
                if (!locked.getBoolean(1)) {
                    return 0;
                }
            }
            try {
                return work.getAsInt();
            } finally {
                statement.execute("SELECT pg_advisory_unlock(" + LOCK_KEY + ")");
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("the broker relay's lock is unavailable", failure);
        }
    }
}
