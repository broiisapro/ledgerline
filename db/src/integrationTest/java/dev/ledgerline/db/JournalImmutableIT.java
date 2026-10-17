package dev.ledgerline.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * FR-1.3, database half: the journal is append-only for every role.
 *
 * <p>{@code ledgerline_owner} owns the tables and may issue the statement, so the trigger is what
 * stops it. {@code ledgerline_app} has no UPDATE/DELETE/TRUNCATE privilege, so the statement fails
 * with 42501 before a trigger is ever reached; both halves are asserted, because removing the
 * trigger alone would not make the journal mutable for the application.
 */
class JournalImmutableIT {

    static Stream<String> mutatingStatements() {
        return Stream.of(
                "UPDATE postings SET amount_minor = amount_minor + 1",
                "DELETE FROM postings",
                "TRUNCATE postings",
                "UPDATE journal_entries SET description = 'tampered'",
                "DELETE FROM journal_entries",
                // journal_entries is referenced by holds, payment_intents, refunds, disputes, payouts,
                // fx_quotes and settlement_records, and PostgreSQL refuses to truncate a referenced
                // table until every referencing table is included, so CASCADE is the statement that
                // actually reaches the BEFORE TRUNCATE trigger
                "TRUNCATE journal_entries CASCADE");
    }

    @ParameterizedTest
    @MethodSource("mutatingStatements")
    void theOwnerCannotMutateTheJournalEither(String sql) throws Exception {
        seedBalancedEntry();

        try (Connection connection = PostgresSupport.asOwner();
             Statement statement = connection.createStatement()) {
            SQLException failure = assertThrows(SQLException.class, () -> statement.executeUpdate(sql));

            assertTrue(failure.getMessage().contains("ledgerline: journal is append-only"),
                    () -> sql + " -> " + failure.getMessage());
        }
    }

    @ParameterizedTest
    @MethodSource("mutatingStatements")
    void theApplicationRoleHasNoPrivilegeToMutateTheJournal(String sql) throws Exception {
        try (Connection connection = PostgresSupport.asApp();
             Statement statement = connection.createStatement()) {
            SQLException failure = assertThrows(SQLException.class, () -> statement.executeUpdate(sql));

            assertEquals("42501", failure.getSQLState(), () -> sql + " -> " + failure.getMessage());
            assertTrue(failure.getMessage().toLowerCase().contains("permission denied"),
                    () -> sql + " -> " + failure.getMessage());
        }
    }

    @Test
    void deletingOneEntriesPostingsIsRejectedToo() throws Exception {
        String entryId = seedBalancedEntry();

        try (Connection connection = PostgresSupport.asOwner();
             PreparedStatement statement = connection.prepareStatement("DELETE FROM postings WHERE entry_id = ?")) {
            statement.setString(1, entryId);
            SQLException failure = assertThrows(SQLException.class, statement::executeUpdate);

            assertTrue(failure.getMessage().contains("ledgerline: journal is append-only"), failure.getMessage());
        }
    }

    /** Inserts a committed, balanced two-posting entry as the owner and returns its id. */
    private static String seedBalancedEntry() throws SQLException {
        String entryId = PostgresSupport.id("je");
        try (Connection connection = PostgresSupport.asOwner()) {
            connection.setAutoCommit(false);
            String debit = PostgresSupport.account(connection, "CAD");
            String credit = PostgresSupport.account(connection, "CAD");
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO journal_entries (id, type, description, effective_at)
                    VALUES (?, 'TRANSFER', 'append-only fixture', now())
                    """)) {
                statement.setString(1, entryId);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO postings (id, entry_id, account_id, currency, layer, amount_minor, effective_at)
                    VALUES (?, ?, ?, 'CAD', 'POSTED', ?, now())
                    """)) {
                statement.setString(1, PostgresSupport.id("pst"));
                statement.setString(2, entryId);
                statement.setString(3, debit);
                statement.setLong(4, 250);
                statement.executeUpdate();
                statement.setString(1, PostgresSupport.id("pst"));
                statement.setString(3, credit);
                statement.setLong(4, -250);
                statement.executeUpdate();
            }
            connection.commit();
        }
        return entryId;
    }
}
