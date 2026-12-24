package dev.ledgerline.api.payments;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PROCESSOR_ATTEMPTS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;

import dev.ledgerline.api.common.MerchantId;
import dev.ledgerline.core.CurrencyCode;
import dev.ledgerline.core.PiState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

/**
 * Turns {@code payment_intents} rows into {@link PaymentIntent}s, adding the two parts that live in
 * other tables: the refund summary and the processor reference. Every read of an intent goes
 * through here, so a list and a single read can never disagree about the same row.
 */
@Component
public class PaymentIntentRows {

    private final DSLContext dsl;

    public PaymentIntentRows(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    /** One intent. */
    PaymentIntent toIntent(MerchantId merchant, Record row) {
        String id = row.get(PAYMENT_INTENTS.ID);
        return toIntent(row, refundSummary(merchant, List.of(id)).getOrDefault(id, Summary.EMPTY),
                processorRef(id).orElse(null));
    }

    /** The merchant's intents in the order of the rows, with one extra query per table, not per row. */
    public List<PaymentIntent> toIntents(MerchantId merchant, List<? extends Record> rows) {
        List<String> ids = rows.stream().map(row -> row.get(PAYMENT_INTENTS.ID)).toList();
        Map<String, Summary> summaries = refundSummary(merchant, ids);
        Map<String, String> refs = processorRefs(ids);
        List<PaymentIntent> intents = new ArrayList<>(rows.size());
        for (Record row : rows) {
            String id = row.get(PAYMENT_INTENTS.ID);
            intents.add(toIntent(row, summaries.getOrDefault(id, Summary.EMPTY), refs.get(id)));
        }
        return intents;
    }

    /** The approved charge attempt's processor reference, or empty before a charge is approved. */
    Optional<String> processorRef(String id) {
        return dsl.select(PROCESSOR_ATTEMPTS.PROCESSOR_REF)
                .from(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("payment_intent")
                        .and(PROCESSOR_ATTEMPTS.OBJECT_ID.eq(id))
                        .and(PROCESSOR_ATTEMPTS.KIND.eq("charge"))
                        .and(PROCESSOR_ATTEMPTS.PROCESSOR_REF.isNotNull()))
                .orderBy(PROCESSOR_ATTEMPTS.ATTEMPT_NO.asc())
                .limit(1)
                .fetchOptional(PROCESSOR_ATTEMPTS.PROCESSOR_REF);
    }

    private Map<String, String> processorRefs(List<String> intentIds) {
        if (intentIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> refs = new LinkedHashMap<>();
        for (Record row : dsl.select(PROCESSOR_ATTEMPTS.OBJECT_ID, PROCESSOR_ATTEMPTS.PROCESSOR_REF)
                .from(PROCESSOR_ATTEMPTS)
                .where(PROCESSOR_ATTEMPTS.OBJECT_TYPE.eq("payment_intent")
                        .and(PROCESSOR_ATTEMPTS.OBJECT_ID.in(intentIds))
                        .and(PROCESSOR_ATTEMPTS.KIND.eq("charge"))
                        .and(PROCESSOR_ATTEMPTS.PROCESSOR_REF.isNotNull()))
                .orderBy(PROCESSOR_ATTEMPTS.ATTEMPT_NO.asc())
                .fetch()) {
            refs.putIfAbsent(row.get(PROCESSOR_ATTEMPTS.OBJECT_ID), row.get(PROCESSOR_ATTEMPTS.PROCESSOR_REF));
        }
        return refs;
    }

    private Map<String, Summary> refundSummary(MerchantId merchant, List<String> intentIds) {
        if (intentIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Summary> summaries = new LinkedHashMap<>();
        for (Record row : dsl.select(REFUNDS.PAYMENT_INTENT_ID, DSL.count().as("refund_count"),
                        DSL.coalesce(DSL.sum(REFUNDS.AMOUNT_MINOR), 0L).as("refund_total"))
                .from(REFUNDS)
                .where(REFUNDS.MERCHANT_ID.eq(merchant.value())
                        .and(REFUNDS.PAYMENT_INTENT_ID.in(intentIds))
                        .and(REFUNDS.STATUS.ne("failed")))
                .groupBy(REFUNDS.PAYMENT_INTENT_ID)
                .fetch()) {
            summaries.put(row.get(REFUNDS.PAYMENT_INTENT_ID),
                    new Summary(row.get("refund_total", Long.class), row.get("refund_count", Integer.class)));
        }
        return summaries;
    }

    private static PaymentIntent toIntent(Record row, Summary summary, String processorRef) {
        return new PaymentIntent(
                row.get(PAYMENT_INTENTS.ID),
                new MerchantId(row.get(PAYMENT_INTENTS.MERCHANT_ID)),
                row.get(PAYMENT_INTENTS.AMOUNT_MINOR),
                CurrencyCode.valueOf(row.get(PAYMENT_INTENTS.CURRENCY)),
                row.get(PAYMENT_INTENTS.DESCRIPTION),
                PiState.fromWire(row.get(PAYMENT_INTENTS.STATUS))
                        .orElseThrow(() -> new IllegalStateException("unknown intent state")),
                row.get(PAYMENT_INTENTS.FAILURE_CODE),
                ReviewStatus.fromWire(row.get(PAYMENT_INTENTS.REVIEW_STATUS)),
                row.get(PAYMENT_INTENTS.PM_BRAND),
                row.get(PAYMENT_INTENTS.PM_LAST4),
                row.get(PAYMENT_INTENTS.PM_EXP_MONTH),
                row.get(PAYMENT_INTENTS.PM_EXP_YEAR),
                processorRef,
                row.get(PAYMENT_INTENTS.FEE_MINOR),
                row.get(PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR),
                row.get(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR),
                summary.count(),
                row.get(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE),
                row.get(PAYMENT_INTENTS.CAPTURE_ENTRY_ID),
                row.get(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID),
                PaymentJson.fromJsonb(row.get(PAYMENT_INTENTS.METADATA)),
                row.get(PAYMENT_INTENTS.VERSION),
                row.get(PAYMENT_INTENTS.CREATED_AT).toInstant(),
                row.get(PAYMENT_INTENTS.UPDATED_AT).toInstant());
    }

    /** The refund totals already reserved or approved, for the intent's refund summary. */
    private record Summary(long total, long count) {

        static final Summary EMPTY = new Summary(0, 0);
    }
}
