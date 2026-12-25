package dev.ledgerline.db;

import static dev.ledgerline.db.PostgresSupport.assertRefused;
import static dev.ledgerline.db.PostgresSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The event log of payments: one numbered sequence per payment that can only grow. As with the
 * journal, the trigger stops the owner and the missing privilege stops the application role.
 */
class PaymentIntentEventsIT {

    private static final String EVENT = """
            INSERT INTO payment_intent_events (id, intent_id, seq, type, payload, occurred_at)
            VALUES (?, ?, ?, ?, ?::jsonb, now())
            """;

    static Stream<String> mutatingStatements() {
        return Stream.of(
                "UPDATE payment_intent_events SET seq = seq + 1",
                "DELETE FROM payment_intent_events",
                "TRUNCATE payment_intent_events",
                // the way around it through the table the events point to
                "TRUNCATE payment_intents CASCADE");
    }

    @ParameterizedTest
    @MethodSource("mutatingStatements")
    void theOwnerCannotChangeOrRemoveAnEvent(String sql) throws Exception {
        try (Connection connection = PostgresSupport.asOwner();
             Statement statement = connection.createStatement()) {
            // the row triggers only fire when there is a row
            execute(connection, EVENT, id(), intent(connection), 1L, "canceled", "{}");

            SQLException failure = assertThrows(SQLException.class, () -> statement.executeUpdate(sql));

            assertTrue(failure.getMessage().contains("is append-only"), () -> sql + " -> " + failure.getMessage());
        }
    }

    @ParameterizedTest
    @MethodSource("mutatingStatements")
    void theApplicationRoleHasNoPrivilegeToChangeOrRemoveAnEvent(String sql) throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            assertRefused("42501", connection, sql);
        }
    }

    @Test
    void theApplicationRoleCanAddAndReadAndNothingElse() throws Exception {
        assertEquals(List.of("INSERT", "SELECT"), PostgresSupport.appPrivileges("payment_intent_events"));
    }

    @Test
    void twoWritersCannotBothTakeTheSameNumber() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            String intent = intent(connection);

            assertEquals(1, execute(connection, EVENT, id(), intent, 1L, "canceled", "{}"));
            assertRefused("23505", connection, EVENT, id(), intent, 1L, "canceled", "{}");
            assertEquals(1, execute(connection, EVENT, id(), intent, 2L, "canceled", "{}"));
            assertEquals(1, execute(connection, EVENT, id(), intent(connection), 1L, "canceled", "{}"));
        }
    }

    @Test
    void anEventThatCouldNeverBeReplayedIsRefused() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            String intent = intent(connection);

            assertRefused("23514", connection, EVENT, id(), intent, 0L, "canceled", "{}");
            assertRefused("23514", connection, EVENT, id(), intent, 1L, "cancelled", "{}");
            assertRefused("23514", connection, EVENT, id(), intent, 1L, "canceled", "[]");
            assertRefused("23503", connection, EVENT, id(), "pi_unknown", 1L, "canceled", "{}");
        }
    }

    private static String intent(Connection connection) throws SQLException {
        return PostgresSupport.paymentIntent(connection, PostgresSupport.merchant(connection));
    }

    private static String id() {
        return PostgresSupport.id("pie");
    }
}
