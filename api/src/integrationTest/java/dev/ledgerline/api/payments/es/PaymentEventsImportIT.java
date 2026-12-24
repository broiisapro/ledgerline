package dev.ledgerline.api.payments.es;

import static dev.ledgerline.db.jooq.Tables.ACCOUNTS;
import static dev.ledgerline.db.jooq.Tables.JOURNAL_ENTRIES;
import static dev.ledgerline.db.jooq.Tables.MERCHANTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENTS;
import static dev.ledgerline.db.jooq.Tables.PAYMENT_INTENT_EVENTS;
import static dev.ledgerline.db.jooq.Tables.POSTINGS;
import static dev.ledgerline.db.jooq.Tables.REFUNDS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.ledgerline.api.PostgresIT;
import dev.ledgerline.core.PiState;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.json.JsonMapper;

/**
 * The migration that gives existing payments their events, run on a database from before the event
 * log: a schema of its own is migrated up to that point, filled with payments, and then migrated
 * the rest of the way. Replaying what the migration wrote gives back every row, column by column.
 */
class PaymentEventsImportIT extends PostgresIT {

    /** The last version without the event log; the question mark allows it to be missing. */
    private static final String BEFORE = "532?";
    private static final OffsetDateTime CREATED = OffsetDateTime.of(2026, 11, 1, 12, 0, 0, 123_456_000, ZoneOffset.UTC);
    private static final OffsetDateTime CHANGED = CREATED.plusDays(3).plusNanos(1_000);
    private static final String MERCHANT = "mch_1";

    @Value("${spring.flyway.url}")
    private String url;
    @Value("${spring.flyway.user}")
    private String owner;
    @Value("${spring.flyway.password}")
    private String password;

    @Test
    void replayingTheImportedEventsGivesBackEveryRow() throws Exception {
        String schema = "before_payment_events";
        migrate(schema, BEFORE);
        try (Connection connection = connect(schema)) {
            DSLContext dsl = DSL.using(connection, SQLDialect.POSTGRES);
            insertPayments(dsl);

            migrate(schema, "latest");

            Map<String, List<SequencedEvent>> events = events(dsl);
            List<String> differences = new ArrayList<>();
            List<Record> rows = new ArrayList<>(dsl.selectFrom(PAYMENT_INTENTS).fetch());
            for (Record row : rows) {
                PaymentIntentAggregate replayed =
                        PaymentIntentAggregate.replay(events.get(row.get(PAYMENT_INTENTS.ID)));
                for (Field<?> column : PAYMENT_INTENTS.fields()) {
                    Object stored = row.get(column) instanceof OffsetDateTime time ? time.toInstant() : row.get(column);
                    if (!Objects.equals(stored, value(replayed, column.getName()))) {
                        differences.add("%s %s: the row has %s, the replay %s".formatted(replayed.id(),
                                column.getName(), stored, value(replayed, column.getName())));
                    }
                }
            }
            assertEquals(List.of(), differences);
            assertEquals(Stream.of(PiState.values()).map(PiState::wireName).collect(Collectors.toSet()),
                    rows.stream().map(row -> row.get(PAYMENT_INTENTS.STATUS)).collect(Collectors.toSet()),
                    "every status is covered");

            assertEquals(List.of("created"), types(events, "pi_new"), "nothing to import for an untouched payment");
            assertEquals(List.of("created", "imported"), types(events, "pi_new_but_updated"));
            assertEquals(List.of("created", "imported"), types(events, "pi_succeeded"));

            assertEquals(Map.of("re_open_1", 200L, "re_open_2", 50L), openRefunds(events, "pi_partly_refunded_open"));
            assertEquals(Map.of(), openRefunds(events, "pi_partly_refunded"));
        }
    }

    @Test
    void aDatabaseWithoutPaymentsGetsNoEvents() throws Exception {
        String schema = "without_payments";
        migrate(schema, BEFORE);
        migrate(schema, "latest");
        try (Connection connection = connect(schema)) {
            assertEquals(0, DSL.using(connection, SQLDialect.POSTGRES).fetchCount(PAYMENT_INTENT_EVENTS));
        }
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

    /** One payment for every way a row can look today, with the columns the application would have set. */
    private static void insertPayments(DSLContext dsl) {
        dsl.insertInto(MERCHANTS).set(MERCHANTS.ID, MERCHANT).set(MERCHANTS.NAME, "import test").execute();
        entry(dsl, "je_capture");
        entry(dsl, "je_settlement");

        Map<Field<?>, Object> card = Map.of(PAYMENT_INTENTS.PM_BRAND, "visa", PAYMENT_INTENTS.PM_LAST4, "0042",
                PAYMENT_INTENTS.PM_EXP_MONTH, 12, PAYMENT_INTENTS.PM_EXP_YEAR, 2099);
        Map<Field<?>, Object> captured = with(card, Map.of(PAYMENT_INTENTS.PROCESSOR_OUTCOME, "approved",
                PAYMENT_INTENTS.FEE_MINOR, 59L, PAYMENT_INTENTS.AMOUNT_CAPTURED_MINOR, 1_000L,
                PAYMENT_INTENTS.CAPTURE_ENTRY_ID, "je_capture"));
        Map<Field<?>, Object> settled = with(captured, Map.of(PAYMENT_INTENTS.SETTLEMENT_ENTRY_ID, "je_settlement"));

        payment(dsl, "pi_new", "requires_payment_method", 0, Map.of(PAYMENT_INTENTS.UPDATED_AT, CREATED,
                PAYMENT_INTENTS.DESCRIPTION, "caf\u00e9 \"quoted\"",
                PAYMENT_INTENTS.METADATA, JSONB.valueOf("{\"order\": \"7\", \"Empty\": \"\"}")));
        payment(dsl, "pi_new_but_updated", "requires_payment_method", 0, Map.of());
        payment(dsl, "pi_canceled", "canceled", 1, Map.of());

        payment(dsl, "pi_processing", "processing", 2, card);
        payment(dsl, "pi_answer_lost", "processing", 3,
                with(card, Map.of(PAYMENT_INTENTS.PROCESSOR_OUTCOME, "unknown")));
        payment(dsl, "pi_held", "processing", 3, with(card, Map.of(PAYMENT_INTENTS.REVIEW_STATUS, "pending")));
        payment(dsl, "pi_let_through", "processing", 4, with(card, Map.of(PAYMENT_INTENTS.REVIEW_STATUS, "approved")));

        payment(dsl, "pi_declined", "failed", 4, with(card, Map.of(PAYMENT_INTENTS.PROCESSOR_OUTCOME, "declined",
                PAYMENT_INTENTS.FAILURE_CODE, "insufficient_funds")));
        payment(dsl, "pi_blocked", "failed", 4, with(card, Map.of(PAYMENT_INTENTS.FAILURE_CODE, "risk_blocked")));
        payment(dsl, "pi_rejected", "failed", 5, with(card, Map.of(PAYMENT_INTENTS.FAILURE_CODE, "risk_rejected",
                PAYMENT_INTENTS.REVIEW_STATUS, "rejected")));

        payment(dsl, "pi_succeeded", "succeeded", 4, captured);
        payment(dsl, "pi_succeeded_after_review", "succeeded", 6,
                with(captured, Map.of(PAYMENT_INTENTS.REVIEW_STATUS, "approved")));
        payment(dsl, "pi_settled", "succeeded", 4, settled);
        payment(dsl, "pi_first_refund_open", "succeeded", 5, refunded(captured, 100));
        refund(dsl, "re_first", "pi_first_refund_open", 100, "pending");

        payment(dsl, "pi_partly_refunded", "partially_refunded", 8, refunded(captured, 400));
        refund(dsl, "re_done", "pi_partly_refunded", 400, "succeeded");
        refund(dsl, "re_declined", "pi_partly_refunded", 600, "failed");
        payment(dsl, "pi_partly_refunded_open", "partially_refunded", 8, refunded(settled, 650));
        refund(dsl, "re_partly", "pi_partly_refunded_open", 400, "succeeded");
        refund(dsl, "re_open_1", "pi_partly_refunded_open", 200, "pending");
        refund(dsl, "re_open_2", "pi_partly_refunded_open", 50, "pending");
        payment(dsl, "pi_refunded", "refunded", 6, refunded(settled, 1_000));
        refund(dsl, "re_all", "pi_refunded", 1_000, "succeeded");
        // the status became final while another refund was open, which was then declined
        payment(dsl, "pi_refunded_with_a_rest", "refunded", 8, refunded(captured, 400));

        payment(dsl, "pi_disputed", "disputed", 5, before("succeeded", captured));
        payment(dsl, "pi_disputed_after_refund", "disputed", 8,
                before("partially_refunded", refunded(settled, 500)));
        refund(dsl, "re_during_dispute", "pi_disputed_after_refund", 100, "pending");
        payment(dsl, "pi_dispute_won", "succeeded", 6, before("succeeded", settled));
        payment(dsl, "pi_dispute_won_after_refund", "partially_refunded", 8,
                before("partially_refunded", refunded(captured, 400)));
        payment(dsl, "pi_dispute_lost", "dispute_lost", 6, before("succeeded", settled));
    }

    private static Map<Field<?>, Object> refunded(Map<Field<?>, Object> columns, long amount) {
        return with(columns, Map.of(PAYMENT_INTENTS.AMOUNT_REFUNDED_MINOR, amount));
    }

    private static Map<Field<?>, Object> before(String status, Map<Field<?>, Object> columns) {
        return with(columns, Map.of(PAYMENT_INTENTS.STATUS_BEFORE_DISPUTE, status));
    }

    private static Map<Field<?>, Object> with(Map<Field<?>, Object> columns, Map<Field<?>, Object> more) {
        Map<Field<?>, Object> all = new LinkedHashMap<>(columns);
        all.putAll(more);
        return all;
    }

    private static void payment(DSLContext dsl, String id, String status, long version, Map<Field<?>, Object> columns) {
        Map<Field<?>, Object> row = new LinkedHashMap<>();
        row.put(PAYMENT_INTENTS.ID, id);
        row.put(PAYMENT_INTENTS.MERCHANT_ID, MERCHANT);
        row.put(PAYMENT_INTENTS.AMOUNT_MINOR, 1_000L);
        row.put(PAYMENT_INTENTS.CURRENCY, "CAD");
        row.put(PAYMENT_INTENTS.STATUS, status);
        row.put(PAYMENT_INTENTS.VERSION, version);
        row.put(PAYMENT_INTENTS.CREATED_AT, CREATED);
        row.put(PAYMENT_INTENTS.UPDATED_AT, CHANGED);
        dsl.insertInto(PAYMENT_INTENTS).set(with(row, columns)).execute();
    }

    private static void refund(DSLContext dsl, String id, String paymentId, long amount, String status) {
        dsl.insertInto(REFUNDS)
                .set(REFUNDS.ID, id)
                .set(REFUNDS.MERCHANT_ID, MERCHANT)
                .set(REFUNDS.PAYMENT_INTENT_ID, paymentId)
                .set(REFUNDS.AMOUNT_MINOR, amount)
                .set(REFUNDS.CURRENCY, "CAD")
                .set(REFUNDS.STATUS, status)
                .execute();
    }

    /** A balanced entry for the columns that point to the journal. */
    private static void entry(DSLContext dsl, String id) {
        dsl.transaction(configuration -> {
            DSLContext transaction = configuration.dsl();
            transaction.insertInto(JOURNAL_ENTRIES)
                    .set(JOURNAL_ENTRIES.ID, id)
                    .set(JOURNAL_ENTRIES.TYPE, "TRANSFER")
                    .set(JOURNAL_ENTRIES.DESCRIPTION, id)
                    .set(JOURNAL_ENTRIES.EFFECTIVE_AT, CREATED)
                    .execute();
            for (long amount : new long[] {250, -250}) {
                String side = id + (amount > 0 ? "_debit" : "_credit");
                transaction.insertInto(ACCOUNTS)
                        .set(ACCOUNTS.ID, side)
                        .set(ACCOUNTS.CODE, side)
                        .set(ACCOUNTS.TYPE, "ASSET")
                        .set(ACCOUNTS.CURRENCY, "CAD")
                        .set(ACCOUNTS.NAME, side)
                        .execute();
                transaction.insertInto(POSTINGS)
                        .set(POSTINGS.ID, side)
                        .set(POSTINGS.ENTRY_ID, id)
                        .set(POSTINGS.ACCOUNT_ID, side)
                        .set(POSTINGS.CURRENCY, "CAD")
                        .set(POSTINGS.LAYER, "POSTED")
                        .set(POSTINGS.AMOUNT_MINOR, amount)
                        .set(POSTINGS.EFFECTIVE_AT, CREATED)
                        .execute();
            }
        });
    }

    private static Map<String, List<SequencedEvent>> events(DSLContext dsl) {
        return dsl.selectFrom(PAYMENT_INTENT_EVENTS)
                .orderBy(PAYMENT_INTENT_EVENTS.INTENT_ID, PAYMENT_INTENT_EVENTS.SEQ)
                .fetch()
                .stream()
                .map(row -> new SequencedEvent(row.get(PAYMENT_INTENT_EVENTS.INTENT_ID),
                        row.get(PAYMENT_INTENT_EVENTS.SEQ), row.get(PAYMENT_INTENT_EVENTS.OCCURRED_AT).toInstant(),
                        PaymentEventJson.read(row.get(PAYMENT_INTENT_EVENTS.TYPE),
                                row.get(PAYMENT_INTENT_EVENTS.PAYLOAD))))
                .collect(Collectors.groupingBy(SequencedEvent::intentId));
    }

    private static List<String> types(Map<String, List<SequencedEvent>> events, String paymentId) {
        return events.get(paymentId).stream().map(event -> PaymentEventJson.type(event.event())).toList();
    }

    private static Map<String, Long> openRefunds(Map<String, List<SequencedEvent>> events, String paymentId) {
        return PaymentIntentAggregate.replay(events.get(paymentId)).openRefunds();
    }

    private void migrate(String schema, String target) {
        Flyway.configure()
                .dataSource(url, owner, password)
                .locations("classpath:db/migration")
                .schemas(schema)
                .outOfOrder(true)
                .target(target)
                .load()
                .migrate();
    }

    private Connection connect(String schema) throws SQLException {
        return DriverManager.getConnection(url + "?currentSchema=" + schema, owner, password);
    }
}
