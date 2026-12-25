package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.ConcurrencyRetryPolicy;
import dev.ledgerline.api.outbox.DomainEvent;
import dev.ledgerline.api.outbox.EventPublisher;
import dev.ledgerline.api.payments.PaymentIntents;
import java.time.Clock;
import java.util.List;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

/**
 * Publishes a first {@link PaymentsListReadModel#CHANGED} event for every payment that has none,
 * because it was last changed before that event existed.
 */
@Component
class PaymentsBackfill {

    private static final int BATCH = 200;

    private final DSLContext dsl;
    private final ConcurrencyRetryPolicy retryPolicy;
    private final TransactionHelper transactions;
    private final PaymentIntents payments;
    private final EventPublisher publisher;
    private final Clock clock;

    PaymentsBackfill(DSLContext dsl, ConcurrencyRetryPolicy retryPolicy, TransactionHelper transactions,
            PaymentIntents payments, EventPublisher publisher, Clock clock) {
        this.dsl = dsl;
        this.retryPolicy = retryPolicy;
        this.transactions = transactions;
        this.payments = payments;
        this.publisher = publisher;
        this.clock = clock;
    }

    /** Returns how many payments got an event. */
    int publishMissing() {
        int published = 0;
        String after = "";
        while (true) {
            List<String> batch = dsl.select(PAYMENT_INTENTS.ID).from(PAYMENT_INTENTS)
                    .where(PAYMENT_INTENTS.ID.gt(after).and(hasNoEvent()))
                    .orderBy(PAYMENT_INTENTS.ID)
                    .limit(BATCH)
                    .fetch(PAYMENT_INTENTS.ID);
            if (batch.isEmpty()) {
                return published;
            }
            // In a serializable transaction the lock fails when a payment has changed since the start.
            published += retryPolicy.retry(() -> transactions.inTransaction(() -> publish(batch)));
            after = batch.getLast();
        }
    }

    /**
     * The lock keeps a payment from changing until its event is written, so an older state can't
     * follow a newer one. Whoever held it before may have published, hence the second look.
     */
    private int publish(List<String> batch) {
        dsl.select(PAYMENT_INTENTS.ID).from(PAYMENT_INTENTS)
                .where(PAYMENT_INTENTS.ID.in(batch))
                .orderBy(PAYMENT_INTENTS.ID)
                .forUpdate()
                .execute();
        var missing = dsl.select(PAYMENT_INTENTS.ID, PAYMENT_INTENTS.MERCHANT_ID).from(PAYMENT_INTENTS)
                .where(PAYMENT_INTENTS.ID.in(batch).and(hasNoEvent()))
                .orderBy(PAYMENT_INTENTS.ID)
                .fetch();
        missing.forEach(row -> {
            MerchantId merchant = new MerchantId(row.value2());
            publisher.publish(new DomainEvent(PaymentsListReadModel.CHANGED, PaymentsListReadModel.AGGREGATE_TYPE,
                    row.value1(), merchant, payments.canonicalObject(payments.require(merchant, row.value1())),
                    clock.instant()));
        });
        return missing.size();
    }

    private static Condition hasNoEvent() {
        return DSL.notExists(DSL.selectOne().from(OUTBOX_EVENTS)
                .where(OUTBOX_EVENTS.AGGREGATE_TYPE.eq(PaymentsListReadModel.AGGREGATE_TYPE)
                        .and(OUTBOX_EVENTS.AGGREGATE_ID.eq(PAYMENT_INTENTS.ID))));
    }
}
