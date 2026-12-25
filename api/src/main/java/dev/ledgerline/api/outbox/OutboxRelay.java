package dev.ledgerline.api.outbox;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_DELIVERIES;
import static dev.ledgerline.db.jooq.Tables.WEBHOOK_ENDPOINTS;

import dev.ledgerline.api.common.IdGenerator;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The outbox relay of FR-1.19 and decision K4: polling, never CDC.
 *
 * <p>One batch is one transaction: events are claimed oldest first with
 * {@code FOR UPDATE SKIP LOCKED}, so any number of relay instances cooperate without seeing each
 * other's rows; each event is fanned out to every active endpoint of its merchant subscribed to its
 * type, with {@code ON CONFLICT (endpoint_id, event_id) DO NOTHING} as the duplicate guard; and the
 * event is marked relayed in the same transaction, so a crash rolls the fan-out back with it and the
 * next poll redoes the whole batch exactly once.
 */
@Component
public class OutboxRelay {

    private static final String ACTIVE_ENDPOINT = "active";
    private static final String PENDING_DELIVERY = "pending";

    private final DSLContext dsl;
    private final IdGenerator ids;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final int batchSize;

    public OutboxRelay(DSLContext dsl, IdGenerator ids, Clock clock, MeterRegistry metrics,
            OutboxProperties properties) {
        this.dsl = dsl;
        this.ids = ids;
        this.clock = clock;
        this.metrics = metrics;
        this.batchSize = properties.relay().batchSize();
    }

    /** Relays at most one batch; returns how many events were fanned out and marked. */
    @Transactional
    public int relayBatch() {
        List<Record> events = dsl.selectFrom(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.RELAYED_AT.isNull())
                .orderBy(OUTBOX_EVENTS.SEQ)
                .limit(batchSize)
                .forUpdate()
                .skipLocked()
                .fetch();
        if (events.isEmpty()) {
            return 0;
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        for (Record event : events) {
            String merchantId = event.get(OUTBOX_EVENTS.MERCHANT_ID);
            if (merchantId != null) {
                fanOut(event, merchantId, now);
            }
            dsl.update(OUTBOX_EVENTS)
                    .set(OUTBOX_EVENTS.RELAYED_AT, now)
                    .where(OUTBOX_EVENTS.SEQ.eq(event.get(OUTBOX_EVENTS.SEQ)))
                    .execute();
            recordLag(event);
        }
        return events.size();
    }

    private void fanOut(Record event, String merchantId, OffsetDateTime now) {
        String eventId = event.get(OUTBOX_EVENTS.ID);
        String type = event.get(OUTBOX_EVENTS.TYPE);
        List<String> endpointIds = dsl.select(WEBHOOK_ENDPOINTS.ID)
                .from(WEBHOOK_ENDPOINTS)
                .where(WEBHOOK_ENDPOINTS.MERCHANT_ID.eq(merchantId)
                        .and(WEBHOOK_ENDPOINTS.STATUS.eq(ACTIVE_ENDPOINT))
                        .and(WEBHOOK_ENDPOINTS.ENABLED_EVENTS.contains(new String[] {type})))
                .fetch(WEBHOOK_ENDPOINTS.ID);
        for (String endpointId : endpointIds) {
            dsl.insertInto(WEBHOOK_DELIVERIES)
                    .columns(WEBHOOK_DELIVERIES.ID, WEBHOOK_DELIVERIES.ENDPOINT_ID,
                            WEBHOOK_DELIVERIES.EVENT_ID, WEBHOOK_DELIVERIES.STATUS,
                            WEBHOOK_DELIVERIES.NEXT_ATTEMPT_AT, WEBHOOK_DELIVERIES.CREATED_AT)
                    .values(ids.next("whd"), endpointId, eventId, PENDING_DELIVERY, now, now)
                    .onConflict(WEBHOOK_DELIVERIES.ENDPOINT_ID, WEBHOOK_DELIVERIES.EVENT_ID)
                    .doNothing()
                    .execute();
        }
    }

    private void recordLag(Record event) {
        Duration lag = Duration.between(event.get(OUTBOX_EVENTS.OCCURRED_AT).toInstant(), clock.instant());
        metrics.timer("ledgerline.outbox.lag").record(lag.isNegative() ? Duration.ZERO : lag);
    }
}
