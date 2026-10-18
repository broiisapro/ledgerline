package dev.ledgerline.api.outbox;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;

import dev.ledgerline.api.common.IdGenerator;
import java.time.ZoneOffset;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The transactional outbox writer of FR-1.19: one {@code outbox_events} row in the caller's
 * transaction, so a rolled-back change leaves no event and a committed one loses none.
 *
 * <p>{@code publish} is {@link Propagation#MANDATORY} on the frozen port as well, so publishing
 * outside a business transaction fails loudly instead of writing an orphan no effect explains.
 */
@Component
public class PostgresEventPublisher implements EventPublisher {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final DSLContext dsl;
    private final IdGenerator ids;

    public PostgresEventPublisher(DSLContext dsl, IdGenerator ids) {
        this.dsl = dsl;
        this.ids = ids;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(DomainEvent event) {
        dsl.insertInto(OUTBOX_EVENTS)
                .columns(OUTBOX_EVENTS.ID, OUTBOX_EVENTS.MERCHANT_ID, OUTBOX_EVENTS.TYPE,
                        OUTBOX_EVENTS.AGGREGATE_TYPE, OUTBOX_EVENTS.AGGREGATE_ID, OUTBOX_EVENTS.API_OBJECT,
                        OUTBOX_EVENTS.OCCURRED_AT)
                .values(ids.next("evt"), event.merchant().value(), event.type(), event.aggregateType(),
                        event.aggregateId(), JSONB.valueOf(JSON.writeValueAsString(event.canonicalObject())),
                        event.occurredAt().atOffset(ZoneOffset.UTC))
                .execute();
    }
}
