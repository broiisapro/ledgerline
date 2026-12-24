package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.OUTBOX_EVENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;

/**
 * Adds the summary up from payments and refunds. The day comes from the outbox: its event is written
 * with the change itself, and it is the same one {@link DailySummaryReadModel} gets.
 */
class SourceDailySummaryQuery implements DailySummaryQuery {

    private static final Field<LocalDate> DAY =
            DSL.field("({0} at time zone 'UTC')::date", SQLDataType.LOCALDATE, OUTBOX_EVENTS.OCCURRED_AT);

    private final DSLContext dsl;

    SourceDailySummaryQuery(DSLContext dsl) {
        this.dsl = dsl;
    }

    @Override
    public List<DailySummaryRow> rows(MerchantId merchant, LocalDate from, LocalDate to,
            Optional<CurrencyCode> currency) {
        Condition inRange = OUTBOX_EVENTS.OCCURRED_AT.ge(from.atStartOfDay().atOffset(ZoneOffset.UTC))
                .and(OUTBOX_EVENTS.OCCURRED_AT.lt(to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC)));
        var moves = dsl.select(DAY.as("day"), PAYMENT_INTENTS.CURRENCY.as("currency"),
                        PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR.as("gross"),
                        DSL.coalesce(PAYMENT_INTENTS.FEE_MINOR, 0L).as("fees"),
                        DSL.inline(0L).as("refunds"), DSL.inline(1).as("payment"), DSL.inline(0).as("refund"))
                .from(PAYMENT_INTENTS)
                .join(OUTBOX_EVENTS).on(OUTBOX_EVENTS.AGGREGATE_TYPE.eq("payment_intent")
                        .and(OUTBOX_EVENTS.AGGREGATE_ID.eq(PAYMENT_INTENTS.ID))
                        .and(OUTBOX_EVENTS.TYPE.eq(DailySummaryReadModel.PAYMENT_SUCCEEDED)))
                .where(PAYMENT_INTENTS.MERCHANT_ID.eq(merchant.value()).and(inRange))
                .unionAll(dsl.select(DAY, REFUNDS.CURRENCY, DSL.inline(0L), DSL.inline(0L), REFUNDS.AMOUNT_MINOR,
                                DSL.inline(0), DSL.inline(1))
                        .from(REFUNDS)
                        .join(OUTBOX_EVENTS).on(OUTBOX_EVENTS.AGGREGATE_TYPE.eq("refund")
                                .and(OUTBOX_EVENTS.AGGREGATE_ID.eq(REFUNDS.ID))
                                .and(OUTBOX_EVENTS.TYPE.eq(DailySummaryReadModel.REFUND_SUCCEEDED)))
                        .where(REFUNDS.MERCHANT_ID.eq(merchant.value()).and(inRange)))
                .asTable("moves");
        Field<LocalDate> day = moves.field("day", LocalDate.class);
        Field<String> code = moves.field("currency", String.class);
        return dsl.select(day, code, DSL.sum(moves.field("gross", Long.class)),
                        DSL.sum(moves.field("fees", Long.class)), DSL.sum(moves.field("refunds", Long.class)),
                        DSL.sum(moves.field("payment", Integer.class)), DSL.sum(moves.field("refund", Integer.class)))
                .from(moves)
                .where(currency.map(wanted -> code.eq(wanted.name())).orElse(DSL.noCondition()))
                .groupBy(day, code)
                .orderBy(day, code)
                .fetch(row -> {
                    long gross = row.value3().longValueExact();
                    long fees = row.value4().longValueExact();
                    long refunds = row.value5().longValueExact();
                    return new DailySummaryRow(row.value1(), CurrencyCode.valueOf(row.value2()), gross, fees, refunds,
                            gross - fees - refunds, row.value6().intValueExact(), row.value7().intValueExact());
                });
    }
}
