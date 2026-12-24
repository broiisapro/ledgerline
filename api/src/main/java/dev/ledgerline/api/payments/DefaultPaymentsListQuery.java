package dev.ledgerline.api.payments;

import static dev.ledgerline.api.payments.PaymentIntents.offsetDateTime;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.Page;
import java.util.List;
import java.util.Objects;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

/** Lists intents straight from the {@code payment_intents} table. */
class DefaultPaymentsListQuery implements PaymentsListQuery {

    private final DSLContext dsl;
    private final PaymentIntents intents;
    private final PaymentIntentRows rows;

    DefaultPaymentsListQuery(DSLContext dsl, PaymentIntents intents, PaymentIntentRows rows) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.intents = Objects.requireNonNull(intents, "intents");
        this.rows = Objects.requireNonNull(rows, "rows");
    }

    @Override
    public Page<PaymentIntent> list(MerchantId merchant, PaymentIntents.Filter filter, Cursor cursor, int limit) {
        Objects.requireNonNull(merchant, "merchant");
        Objects.requireNonNull(filter, "filter");
        Objects.requireNonNull(cursor, "cursor");
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100: " + limit);
        }
        Condition condition = PAYMENT_INTENTS.MERCHANT_ID.eq(merchant.value());
        if (filter.state().isPresent()) {
            condition = condition.and(PAYMENT_INTENTS.STATUS.eq(filter.state().get().wireName()));
        }
        if (filter.currency().isPresent()) {
            condition = condition.and(PAYMENT_INTENTS.CURRENCY.eq(filter.currency().get().name()));
        }
        if (filter.createdFrom().isPresent()) {
            condition = condition.and(PAYMENT_INTENTS.CREATED_AT.ge(offsetDateTime(filter.createdFrom().get())));
        }
        if (filter.createdTo().isPresent()) {
            condition = condition.and(PAYMENT_INTENTS.CREATED_AT.le(offsetDateTime(filter.createdTo().get())));
        }
        if (filter.query().isPresent()) {
            String pattern = "%" + filter.query().get() + "%";
            condition = condition.and(DSL.lower(PAYMENT_INTENTS.ID).like(DSL.lower(DSL.val(pattern)))
                    .or(DSL.lower(PAYMENT_INTENTS.DESCRIPTION).like(DSL.lower(DSL.val(pattern)))));
        }
        if (!cursor.isNone()) {
            PaymentIntent cursorIntent = intents.find(merchant, cursor.value())
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            condition = condition.and(DSL.row(PAYMENT_INTENTS.CREATED_AT, PAYMENT_INTENTS.ID)
                    .lt(offsetDateTime(cursorIntent.createdAt()), cursorIntent.id()));
        }
        List<Record> found = dsl.selectFrom(PAYMENT_INTENTS)
                .where(condition)
                .orderBy(PAYMENT_INTENTS.CREATED_AT.desc(), PAYMENT_INTENTS.ID.desc())
                .limit(limit + 1)
                .fetch();
        boolean hasMore = found.size() > limit;
        List<Record> page = hasMore ? found.subList(0, limit) : found;
        List<PaymentIntent> items = rows.toIntents(merchant, page);
        return hasMore ? Page.of(items, Cursor.of(items.getLast().id())) : Page.last(items);
    }
}
