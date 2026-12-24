package dev.ledgerline.db;

import static dev.ledgerline.db.PostgresSupport.assertRefused;
import static dev.ledgerline.db.PostgresSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The tables behind the message broker and the read models: what they accept, what they refuse, and
 * exactly which rights the application role has on them.
 */
class StreamingTablesIT {

    private static final String RELAYED_EVENT = """
            INSERT INTO outbox_broker_offsets (event_id, topic, partition_no, record_offset, relayed_at)
            VALUES (?, 'ledgerline.payments.v1', ?, ?, now())
            """;
    private static final String RELAYED_ENTRY = """
            INSERT INTO ledger_broker_offsets (entry_id, topic, partition_no, record_offset, relayed_at)
            VALUES (?, 'ledgerline.ledger.v1', ?, ?, now())
            """;
    private static final String CONSUMED =
            "INSERT INTO consumer_dedupe (consumer, event_id, consumed_at) VALUES (?, ?, now())";
    private static final String CONSUMER_OFFSET = """
            INSERT INTO consumer_offsets (consumer, topic, partition_no, next_offset, updated_at)
            VALUES (?, 'ledgerline.payments.v1', ?, ?, now())
            """;
    private static final String LISTED_PAYMENT = """
            INSERT INTO rm_payments_list (id, merchant_id, amount_minor, currency, state, created_at, updated_at)
            VALUES (?, 'mch_test', ?, ?, 'succeeded', now(), now())
            """;
    private static final String DAILY_SUMMARY = """
            INSERT INTO rm_merchant_daily_summary (merchant_id, summary_date, currency, gross_minor, fees_minor,
                                                   refunds_minor, net_minor, payments_count, refunds_count, updated_at)
            VALUES (?, DATE '2026-11-02', 'CAD', ?, ?, ?, ?, 2, 1, now())
            """;

    @Test
    void anOutboxEventIsRecordedAsRelayedOnce() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            String event = outboxEvent(connection);

            assertEquals(1, execute(connection, RELAYED_EVENT, event, 0, 41L));

            assertRefused("23505", connection, RELAYED_EVENT, event, 0, 42L);
            assertRefused("23503", connection, RELAYED_EVENT, "evt_unknown", 0, 43L);
            assertRefused("23514", connection, RELAYED_EVENT, outboxEvent(connection), 0, -1L);
        }
    }

    @Test
    void aJournalEntryIsRecordedAsRelayedOnce() throws Exception {
        String entry = PostgresSupport.balancedEntry();
        try (Connection connection = PostgresSupport.asApp()) {
            assertEquals(1, execute(connection, RELAYED_ENTRY, entry, 0, 7L));

            assertRefused("23505", connection, RELAYED_ENTRY, entry, 0, 8L);
            assertRefused("23503", connection, RELAYED_ENTRY, "je_unknown", 0, 9L);
        }
    }

    @Test
    void eachConsumerRemembersAnEventOnce() throws Exception {
        String event = PostgresSupport.id("evt");
        try (Connection connection = PostgresSupport.asApp()) {
            assertEquals(1, execute(connection, CONSUMED, "payments_list", event));
            assertEquals(1, execute(connection, CONSUMED, "daily_summary", event));

            assertRefused("23505", connection, CONSUMED, "payments_list", event);
        }
    }

    @Test
    void aConsumerHasOneOffsetPerPartition() throws Exception {
        String consumer = PostgresSupport.id("consumer");
        try (Connection connection = PostgresSupport.asApp()) {
            assertEquals(1, execute(connection, CONSUMER_OFFSET, consumer, 0, 0L));
            assertEquals(1, execute(connection, CONSUMER_OFFSET, consumer, 1, 0L));

            assertRefused("23505", connection, CONSUMER_OFFSET, consumer, 0, 5L);
            assertRefused("23514", connection, CONSUMER_OFFSET, consumer, 2, -1L);
        }
    }

    @Test
    void aListedPaymentNeedsAPositiveAmountAndASupportedCurrency() throws Exception {
        String id = PostgresSupport.id("pi");
        try (Connection connection = PostgresSupport.asApp()) {
            assertEquals(1, execute(connection, LISTED_PAYMENT, id, 2_500L, "CAD"));

            assertRefused("23505", connection, LISTED_PAYMENT, id, 2_500L, "CAD");
            assertRefused("23514", connection, LISTED_PAYMENT, PostgresSupport.id("pi"), 0L, "CAD");
            assertRefused("23514", connection, LISTED_PAYMENT, PostgresSupport.id("pi"), 2_500L, "GBP");
        }
    }

    @Test
    void aDailySummaryRowAddsUp() throws Exception {
        String merchant = PostgresSupport.id("mch");
        try (Connection connection = PostgresSupport.asApp()) {
            assertEquals(1, execute(connection, DAILY_SUMMARY, merchant, 10_000L, 320L, 2_500L, 7_180L));

            assertRefused("23505", connection, DAILY_SUMMARY, merchant, 10_000L, 320L, 2_500L, 7_180L);
            assertRefused("23514", connection, DAILY_SUMMARY, PostgresSupport.id("mch"),
                    10_000L, 320L, 2_500L, 7_181L);
        }
    }

    @Test
    void theApplicationRoleHasExactlyTheRightsItNeeds() throws Exception {
        assertEquals(List.of("INSERT", "SELECT"), PostgresSupport.appPrivileges("outbox_broker_offsets"));
        assertEquals(List.of("INSERT", "SELECT"), PostgresSupport.appPrivileges("ledger_broker_offsets"));
        // a rebuild forgets what the consumer has seen and empties its read model
        assertEquals(List.of("DELETE", "INSERT", "SELECT"), PostgresSupport.appPrivileges("consumer_dedupe"));
        assertEquals(List.of("INSERT", "SELECT", "UPDATE"), PostgresSupport.appPrivileges("consumer_offsets"));
        assertEquals(List.of("DELETE", "INSERT", "SELECT", "UPDATE"),
                PostgresSupport.appPrivileges("rm_payments_list"));
        assertEquals(List.of("DELETE", "INSERT", "SELECT", "UPDATE"),
                PostgresSupport.appPrivileges("rm_merchant_daily_summary"));
    }

    private static String outboxEvent(Connection connection) throws SQLException {
        String id = PostgresSupport.id("evt");
        execute(connection, """
                INSERT INTO outbox_events (id, type, aggregate_type, aggregate_id, api_object, occurred_at)
                VALUES (?, 'payment_intent.succeeded', 'payment_intent', 'pi_test', '{}', now())
                """, id);
        return id;
    }
}
