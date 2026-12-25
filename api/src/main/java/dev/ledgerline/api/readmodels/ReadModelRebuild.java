package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.CONSUMER_DEDUPE;
import static dev.ledgerline.db.jooq.Tables.CONSUMER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_BROKER_OFFSETS;
import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;

import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.streaming.EventHandler;
import dev.ledgerline.api.streaming.Topics;
import java.util.function.Consumer;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/**
 * Empties a read model and fills it again from the first message of its topics.
 *
 * <p>It is one transaction. Until it commits, queries are answered from the old rows, and when it
 * fails they stay. A running consumer waits for it and then continues from the new position.
 */
class ReadModelRebuild {

    private final DSLContext dsl;
    private final TransactionHelper transactions;
    private final Consumer<EventHandler> catchUp;

    /** @param catchUp lets a handler consume, in this transaction, everything it has not handled */
    ReadModelRebuild(DSLContext dsl, TransactionHelper transactions, Consumer<EventHandler> catchUp) {
        this.dsl = dsl;
        this.transactions = transactions;
        this.catchUp = catchUp;
    }

    /**
     * Returns how many events were read.
     *
     * @throws IllegalStateException when the broker no longer has every event it once confirmed
     */
    int rebuild(ReadModel model) {
        return transactions.inTransaction(() -> {
            dsl.select(CONSUMER_OFFSETS.NEXT_OFFSET).from(CONSUMER_OFFSETS)
                    .where(CONSUMER_OFFSETS.CONSUMER.eq(model.consumer()))
                    .orderBy(CONSUMER_OFFSETS.TOPIC, CONSUMER_OFFSETS.PARTITION_NO)
                    .forUpdate()
                    .execute();
            Long lastRelayed = dsl.select(DSL.max(OUTBOX_EVENTS.SEQ)).from(OUTBOX_EVENTS)
                    .where(isRelayedTo(model)).fetchOne(0, Long.class);
            dsl.update(CONSUMER_OFFSETS).set(CONSUMER_OFFSETS.NEXT_OFFSET, 0L)
                    .where(CONSUMER_OFFSETS.CONSUMER.eq(model.consumer())).execute();
            dsl.deleteFrom(CONSUMER_DEDUPE).where(CONSUMER_DEDUPE.CONSUMER.eq(model.consumer())).execute();
            model.clear();

            catchUp.accept(model);

            int missing = lastRelayed == null ? 0 : dsl.fetchCount(OUTBOX_EVENTS, isRelayedTo(model)
                    .and(OUTBOX_EVENTS.SEQ.le(lastRelayed))
                    .and(DSL.notExists(DSL.selectOne().from(CONSUMER_DEDUPE)
                            .where(CONSUMER_DEDUPE.CONSUMER.eq(model.consumer())
                                    .and(CONSUMER_DEDUPE.EVENT_ID.eq(OUTBOX_EVENTS.ID))))));
            if (missing > 0) {
                throw new IllegalStateException("the broker has lost " + missing + " events of "
                        + model.consumer() + ", so its rows are left as they were");
            }
            return dsl.fetchCount(CONSUMER_DEDUPE, CONSUMER_DEDUPE.CONSUMER.eq(model.consumer()));
        });
    }

    private static Condition isRelayedTo(ReadModel model) {
        return OUTBOX_EVENTS.AGGREGATE_TYPE.in(Topics.aggregateTypesOf(model.topics()))
                .and(DSL.exists(DSL.selectOne().from(OUTBOX_BROKER_OFFSETS)
                        .where(OUTBOX_BROKER_OFFSETS.EVENT_ID.eq(OUTBOX_EVENTS.ID))));
    }
}
