package dev.ledgerline.api.readmodels;

import static dev.ledgerline.db.jooq.Tables.RM_PAYMENTS_LIST;

import dev.ledgerline.api.streaming.ConsumedEvent;
import dev.ledgerline.api.streaming.Topics;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Keeps a copy of every payment as the list shows it. Each event carries the whole payment as it was
 * when a transaction committed, and events of one payment arrive in that order, so the copy is simply
 * replaced.
 */
@Component
class PaymentsListReadModel implements ReadModel {

    /** One per transaction that changed the payment. It is internal: no webhook, not in the event feed. */
    static final String CHANGED = "payment_intent.changed";
    static final String AGGREGATE_TYPE = "payment_intent_state";

    private final DSLContext dsl;

    PaymentsListReadModel(DSLContext dsl) {
        this.dsl = dsl;
    }

    @Override
    public String consumer() {
        return "payments_list";
    }

    @Override
    public Set<String> topics() {
        return Set.of(Topics.PAYMENTS);
    }

    @Override
    public void clear() {
        dsl.deleteFrom(RM_PAYMENTS_LIST).execute();
    }

    @Override
    public void apply(ConsumedEvent event) {
        if (!event.type().equals(CHANGED)) {
            return;
        }
        JsonNode payment = event.object();
        JsonNode card = payment.path("payment_method");
        JsonNode refunds = payment.required("refunds");
        var table = RM_PAYMENTS_LIST;
        Map<Field<?>, Object> values = Map.ofEntries(
                Map.entry(table.MERCHANT_ID, payment.required("merchant_id").stringValue()),
                Map.entry(table.AMOUNT_MINOR, payment.required("amount_minor").longValue()),
                Map.entry(table.CURRENCY, payment.required("currency").stringValue()),
                Map.entry(table.DESCRIPTION, payment.required("description").stringValue()),
                Map.entry(table.STATE, payment.required("state").stringValue()),
                Map.entry(table.FAILURE_CODE, text(payment.path("failure_code"))),
                Map.entry(table.REVIEW_STATUS, text(payment.path("review_status"))),
                Map.entry(table.PM_BRAND, text(card.path("brand"))),
                Map.entry(table.PM_LAST4, text(card.path("last4"))),
                Map.entry(table.PM_EXP_MONTH, number(card.path("exp_month"))),
                Map.entry(table.PM_EXP_YEAR, number(card.path("exp_year"))),
                Map.entry(table.PROCESSOR_REF, text(payment.path("processor_ref"))),
                Map.entry(table.AMOUNT_REFUNDED_MINOR, refunds.required("total_minor").longValue()),
                Map.entry(table.REFUND_COUNT, refunds.required("count").intValue()),
                Map.entry(table.METADATA, JSONB.valueOf(payment.required("metadata").toString())),
                Map.entry(table.CREATED_AT, OffsetDateTime.parse(payment.required("created_at").stringValue())),
                Map.entry(table.UPDATED_AT, OffsetDateTime.parse(payment.required("updated_at").stringValue())));
        dsl.insertInto(table)
                .set(table.ID, event.key())
                .set(values)
                .onConflict(table.ID)
                .doUpdate()
                .set(values)
                .execute();
    }

    private static Field<String> text(JsonNode value) {
        return DSL.val(value.isString() ? value.stringValue() : null, String.class);
    }

    private static Field<Integer> number(JsonNode value) {
        return DSL.val(value.isNumber() ? value.intValue() : null, Integer.class);
    }
}
