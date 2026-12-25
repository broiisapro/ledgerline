package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;
import static dev.ledgerline.db.jooq.Tables.RM_MERCHANT_DAILY_SUMMARY;

import dev.ledgerline.api.streaming.ConsumedEvent;
import dev.ledgerline.api.streaming.Topics;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

/**
 * Keeps one row per merchant, UTC day and currency.
 *
 * <p>The event says that a payment or refund succeeded, and when. The amounts come from its row: the
 * public event has no fee, and none of them changes after the success. So the rows are the same
 * however late or often the events are read.
 */
@Component
class DailySummaryReadModel implements ReadModel {

    static final String PAYMENT_SUCCEEDED = "payment_intent.succeeded";
    static final String REFUND_SUCCEEDED = "refund.succeeded";

    private final DSLContext dsl;

    DailySummaryReadModel(DSLContext dsl) {
        this.dsl = dsl;
    }

    @Override
    public String consumer() {
        return "daily_summary";
    }

    @Override
    public Set<String> topics() {
        return Set.of(Topics.PAYMENTS);
    }

    @Override
    public void apply(ConsumedEvent event) {
        switch (event.type()) {
            case PAYMENT_SUCCEEDED -> dsl.select(PAYMENT_INTENTS.MERCHANT_ID, PAYMENT_INTENTS.CURRENCY,
                            PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR, PAYMENT_INTENTS.FEE_MINOR)
                    .from(PAYMENT_INTENTS)
                    .where(PAYMENT_INTENTS.ID.eq(event.key()))
                    .fetchOptional()
                    .ifPresent(row -> add(event, row.value1(), row.value2(), row.value3(),
                            row.value4() == null ? 0 : row.value4(), 0, 1, 0));
            case REFUND_SUCCEEDED -> dsl.select(REFUNDS.MERCHANT_ID, REFUNDS.CURRENCY, REFUNDS.AMOUNT_MINOR)
                    .from(REFUNDS)
                    .where(REFUNDS.ID.eq(event.key()))
                    .fetchOptional()
                    .ifPresent(row -> add(event, row.value1(), row.value2(), 0, 0, row.value3(), 0, 1));
            default -> {
                // no money of the merchant's moved
            }
        }
    }

    @Override
    public void clear() {
        dsl.deleteFrom(RM_MERCHANT_DAILY_SUMMARY).execute();
    }

    private void add(ConsumedEvent event, String merchantId, String currency, long gross, long fees, long refunds,
            int payments, int refundCount) {
        // the time of the event and not of its handling, so that a rebuild gives the same row
        OffsetDateTime changed = event.created().atOffset(ZoneOffset.UTC);
        var table = RM_MERCHANT_DAILY_SUMMARY;
        dsl.insertInto(table)
                .set(table.MERCHANT_ID, merchantId)
                .set(table.SUMMARY_DATE, event.created().atOffset(ZoneOffset.UTC).toLocalDate())
                .set(table.CURRENCY, currency)
                .set(table.GROSS_MINOR, gross)
                .set(table.FEES_MINOR, fees)
                .set(table.REFUNDS_MINOR, refunds)
                .set(table.NET_MINOR, gross - fees - refunds)
                .set(table.PAYMENTS_COUNT, payments)
                .set(table.REFUNDS_COUNT, refundCount)
                .set(table.UPDATED_AT, changed)
                .onConflict(table.MERCHANT_ID, table.SUMMARY_DATE, table.CURRENCY)
                .doUpdate()
                .set(table.GROSS_MINOR, table.GROSS_MINOR.plus(gross))
                .set(table.FEES_MINOR, table.FEES_MINOR.plus(fees))
                .set(table.REFUNDS_MINOR, table.REFUNDS_MINOR.plus(refunds))
                .set(table.NET_MINOR, table.NET_MINOR.plus(gross - fees - refunds))
                .set(table.PAYMENTS_COUNT, table.PAYMENTS_COUNT.plus(payments))
                .set(table.REFUNDS_COUNT, table.REFUNDS_COUNT.plus(refundCount))
                .set(table.UPDATED_AT, DSL.greatest(table.UPDATED_AT, DSL.val(changed)))
                .execute();
    }
}
