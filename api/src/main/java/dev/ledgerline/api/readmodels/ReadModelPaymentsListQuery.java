package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.RM_PAYMENTS_LIST;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.api.payments.PaymentIntent;
import dev.ledgerline.api.payments.PaymentIntents;
import dev.ledgerline.api.payments.PaymentsListQuery;
import dev.ledgerline.api.payments.ReviewStatus;
import dev.ledgerline.core.Cursor;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.Page;
import dev.ledgerline.core.PiState;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Lists the payments {@link PaymentsListReadModel} keeps, with one query and no joins. */
class ReadModelPaymentsListQuery implements PaymentsListQuery {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {
    };

    private final DSLContext dsl;

    ReadModelPaymentsListQuery(DSLContext dsl) {
        this.dsl = dsl;
    }

    @Override
    public Page<PaymentIntent> list(MerchantId merchant, PaymentIntents.Filter filter, Cursor cursor, int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100: " + limit);
        }
        var table = RM_PAYMENTS_LIST;
        Condition wanted = table.MERCHANT_ID.eq(merchant.value())
                .and(filter.state().map(state -> table.STATE.eq(state.wireName())).orElse(DSL.noCondition()))
                .and(filter.currency().map(code -> table.CURRENCY.eq(code.name())).orElse(DSL.noCondition()))
                .and(filter.createdFrom().map(from -> table.CREATED_AT.ge(from.atOffset(ZoneOffset.UTC)))
                        .orElse(DSL.noCondition()))
                .and(filter.createdTo().map(to -> table.CREATED_AT.le(to.atOffset(ZoneOffset.UTC)))
                        .orElse(DSL.noCondition()))
                .and(filter.query().map(text -> DSL.lower(DSL.val("%" + text + "%")))
                        .map(pattern -> DSL.lower(table.ID).like(pattern)
                                .or(DSL.lower(table.DESCRIPTION).like(pattern)))
                        .orElse(DSL.noCondition()));
        if (!cursor.isNone()) {
            OffsetDateTime createdAt = dsl.select(table.CREATED_AT).from(table)
                    .where(table.ID.eq(cursor.value()).and(table.MERCHANT_ID.eq(merchant.value())))
                    .fetchOptional(table.CREATED_AT)
                    .orElseThrow(() -> new IllegalArgumentException("unknown cursor: " + cursor.value()));
            wanted = wanted.and(DSL.row(table.CREATED_AT, table.ID).lt(createdAt, cursor.value()));
        }
        List<PaymentIntent> found = dsl.selectFrom(table)
                .where(wanted)
                .orderBy(table.CREATED_AT.desc(), table.ID.desc())
                .limit(limit + 1)
                .fetch(ReadModelPaymentsListQuery::payment);
        if (found.size() <= limit) {
            return Page.last(found);
        }
        List<PaymentIntent> page = found.subList(0, limit);
        return Page.of(page, Cursor.of(page.getLast().id()));
    }

    /** What a list doesn't show stays empty: the fee, the captured amount, the entries and the version. */
    private static PaymentIntent payment(Record row) {
        var table = RM_PAYMENTS_LIST;
        String review = row.get(table.REVIEW_STATUS);
        return new PaymentIntent(row.get(table.ID), new MerchantId(row.get(table.MERCHANT_ID)),
                row.get(table.AMOUNT_MINOR), CurrencyCode.valueOf(row.get(table.CURRENCY)),
                row.get(table.DESCRIPTION), PiState.fromWire(row.get(table.STATE)).orElseThrow(),
                row.get(table.FAILURE_CODE),
                review == null ? null : ReviewStatus.valueOf(review.toUpperCase(Locale.ROOT)),
                row.get(table.PM_BRAND), row.get(table.PM_LAST4), row.get(table.PM_EXP_MONTH),
                row.get(table.PM_EXP_YEAR), row.get(table.PROCESSOR_REF), null, 0,
                row.get(table.AMOUNT_REFUNDED_MINOR), row.get(table.REFUND_COUNT), null, null, null,
                JSON.readValue(row.get(table.METADATA).data(), STRING_MAP), 0,
                row.get(table.CREATED_AT).toInstant(), row.get(table.UPDATED_AT).toInstant());
    }
}
