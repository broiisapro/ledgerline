package dev.ledgerline.api.payments.es;

import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_EVENTS;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.Record;
import tools.jackson.databind.json.JsonMapper;

/** Compares rows of {@code payment_intents} with what a replay of their events gives. */
public final class PaymentReplay {

    private PaymentReplay() {
    }

    /** Every column of every payment that differs from the replay of its events. */
    public static List<String> differences(DSLContext dsl, Condition payments) {
        Map<String, List<SequencedEvent>> events = events(dsl, payments);
        List<String> differences = new ArrayList<>();
        for (Record row : dsl.selectFrom(PAYMENT_INTENTS).where(payments).fetch()) {
            PaymentIntentAggregate replayed = PaymentIntentAggregate.replay(
                    events.getOrDefault(row.get(PAYMENT_INTENTS.ID), List.of()));
            if (replayed.status() == null) {
                differences.add(row.get(PAYMENT_INTENTS.ID) + " has no events");
                continue;
            }
            for (Field<?> column : PAYMENT_INTENTS.fields()) {
                Object stored = row.get(column) instanceof OffsetDateTime time ? time.toInstant() : row.get(column);
                if (!Objects.equals(stored, value(replayed, column.getName()))) {
                    differences.add("%s %s: the row has %s, the replay %s".formatted(replayed.id(),
                            column.getName(), stored, value(replayed, column.getName())));
                }
            }
        }
        return differences;
    }

    /** The events of the payments, in order. */
    public static Map<String, List<SequencedEvent>> events(DSLContext dsl, Condition payments) {
        return dsl.selectFrom(PAYMENT_INTENT_EVENTS)
                .where(PAYMENT_INTENT_EVENTS.INTENT_ID.in(
                        dsl.select(PAYMENT_INTENTS.ID).from(PAYMENT_INTENTS).where(payments)))
                .orderBy(PAYMENT_INTENT_EVENTS.INTENT_ID, PAYMENT_INTENT_EVENTS.SEQ)
                .fetch()
                .stream()
                .map(row -> new SequencedEvent(row.get(PAYMENT_INTENT_EVENTS.INTENT_ID),
                        row.get(PAYMENT_INTENT_EVENTS.SEQ), row.get(PAYMENT_INTENT_EVENTS.OCCURRED_AT).toInstant(),
                        PaymentEventJson.read(row.get(PAYMENT_INTENT_EVENTS.TYPE),
                                row.get(PAYMENT_INTENT_EVENTS.PAYLOAD))))
                .collect(Collectors.groupingBy(SequencedEvent::intentId));
    }

    /** Fails for a column it doesn't know, so a new one can't be forgotten in the events. */
    private static Object value(PaymentIntentAggregate payment, String column) {
        return switch (column) {
            case "id" -> payment.id();
            case "merchant_id" -> payment.merchantId();
            case "amount_minor" -> payment.amountMinor();
            case "currency" -> payment.currency().name();
            case "status" -> payment.status().wireName();
            case "description" -> payment.description();
            case "metadata" -> JSONB.valueOf(JsonMapper.shared().writeValueAsString(payment.metadata()));
            case "pm_brand" -> payment.pmBrand();
            case "pm_last4" -> payment.pmLast4();
            case "pm_exp_month" -> payment.pmExpMonth();
            case "pm_exp_year" -> payment.pmExpYear();
            case "failure_code" -> payment.failureCode();
            case "review_status" -> payment.reviewStatus() == null ? null : payment.reviewStatus().wireName();
            case "processor_outcome" -> payment.processorOutcome() == null
                    ? null
                    : payment.processorOutcome().name().toLowerCase(Locale.ROOT);
            case "fee_minor" -> payment.feeMinor();
            case "amount_captured_minor" -> payment.amountCapturedMinor();
            case "amount_refunded_minor" -> payment.amountRefundedMinor();
            case "status_before_dispute" -> payment.statusBeforeDispute() == null
                    ? null
                    : payment.statusBeforeDispute().wireName();
            case "capture_entry_id" -> payment.captureEntryId();
            case "settlement_entry_id" -> payment.settlementEntryId();
            case "version" -> payment.version();
            case "created_at" -> payment.createdAt();
            case "updated_at" -> payment.updatedAt();
            default -> throw new AssertionError("no event carries payment_intents." + column);
        };
    }
}
