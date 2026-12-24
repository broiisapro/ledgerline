package dev.ledgerline.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/**
 * Enforced by the database: an entry that does not balance per currency per layer fails at COMMIT with
 * SQLSTATE 23514 and the {@code ledgerline: unbalanced entry} prefix, for the application role and
 * for the schema owner alike, and an entry with fewer than two postings fails the same way.
 */
class UnbalancedInsertRejectedIT {

    @Test
    void unbalancedInsertIsRejectedAtCommitForTheApplicationRole() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            connection.setAutoCommit(false);
            String entryId = PostgresSupport.id("je");
            String debit = PostgresSupport.account(connection, "CAD");
            String credit = PostgresSupport.account(connection, "CAD");
            insertEntry(connection, entryId);
            insertPosting(connection, entryId, debit, "CAD", "POSTED", 1_000);
            insertPosting(connection, entryId, credit, "CAD", "POSTED", -999);

            SQLException failure = assertThrows(SQLException.class, connection::commit);

            assertEquals("23514", failure.getSQLState(), failure.getMessage());
            assertTrue(failure.getMessage().contains("ledgerline: unbalanced entry " + entryId),
                    failure.getMessage());
        }
    }

    @Test
    void unbalancedInsertIsRejectedAtCommitForTheOwnerRoleToo() throws Exception {
        try (Connection connection = PostgresSupport.asOwner()) {
            connection.setAutoCommit(false);
            String entryId = PostgresSupport.id("je");
            String debit = PostgresSupport.account(connection, "CAD");
            String credit = PostgresSupport.account(connection, "CAD");
            insertEntry(connection, entryId);
            insertPosting(connection, entryId, debit, "CAD", "POSTED", 500);
            insertPosting(connection, entryId, credit, "CAD", "POSTED", -400);

            SQLException failure = assertThrows(SQLException.class, connection::commit);

            assertEquals("23514", failure.getSQLState(), failure.getMessage());
            assertTrue(failure.getMessage().contains("ledgerline: unbalanced entry " + entryId),
                    failure.getMessage());
        }
    }

    @Test
    void anEntryThatOnlyBalancesAcrossLayersIsStillRejected() throws Exception {
        try (Connection connection = PostgresSupport.asOwner()) {
            connection.setAutoCommit(false);
            String entryId = PostgresSupport.id("je");
            String debit = PostgresSupport.account(connection, "CAD");
            String credit = PostgresSupport.account(connection, "CAD");
            insertEntry(connection, entryId);
            insertPosting(connection, entryId, debit, "CAD", "POSTED", 700);
            insertPosting(connection, entryId, credit, "CAD", "PENDING", -700);

            SQLException failure = assertThrows(SQLException.class, connection::commit);

            assertEquals("23514", failure.getSQLState(), failure.getMessage());
            assertTrue(failure.getMessage().contains("ledgerline: unbalanced entry"), failure.getMessage());
        }
    }

    @Test
    void anEntryThatOnlyBalancesAcrossCurrenciesIsStillRejected() throws Exception {
        try (Connection connection = PostgresSupport.asOwner()) {
            connection.setAutoCommit(false);
            String entryId = PostgresSupport.id("je");
            String cad = PostgresSupport.account(connection, "CAD");
            String usd = PostgresSupport.account(connection, "USD");
            insertEntry(connection, entryId);
            insertPosting(connection, entryId, cad, "CAD", "POSTED", 250);
            insertPosting(connection, entryId, usd, "USD", "POSTED", -250);

            SQLException failure = assertThrows(SQLException.class, connection::commit);

            assertEquals("23514", failure.getSQLState(), failure.getMessage());
            assertTrue(failure.getMessage().contains("ledgerline: unbalanced entry"), failure.getMessage());
        }
    }

    @Test
    void anEntryWithASinglePostingIsRejected() throws Exception {
        try (Connection connection = PostgresSupport.asApp()) {
            connection.setAutoCommit(false);
            String entryId = PostgresSupport.id("je");
            String account = PostgresSupport.account(connection, "CAD");
            insertEntry(connection, entryId);
            insertPosting(connection, entryId, account, "CAD", "POSTED", 1_000);

            SQLException failure = assertThrows(SQLException.class, connection::commit);

            assertEquals("23514", failure.getSQLState(), failure.getMessage());
            assertTrue(failure.getMessage().contains("ledgerline: unbalanced entry " + entryId),
                    failure.getMessage());
        }
    }

    @Test
    void aBalancedRawInsertCommits() throws Exception {
        String entryId = PostgresSupport.id("je");
        try (Connection connection = PostgresSupport.asApp()) {
            connection.setAutoCommit(false);
            String debit = PostgresSupport.account(connection, "CAD");
            String credit = PostgresSupport.account(connection, "CAD");
            insertEntry(connection, entryId);
            insertPosting(connection, entryId, debit, "CAD", "POSTED", 1_234);
            insertPosting(connection, entryId, credit, "CAD", "POSTED", -1_234);
            connection.commit();
        }

        try (Connection connection = PostgresSupport.asApp();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT count(*) FROM postings WHERE entry_id = ?")) {
            statement.setString(1, entryId);
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    @Test
    void aPostingInTheWrongCurrencyIsRejectedByTheCompositeForeignKey() throws Exception {
        try (Connection connection = PostgresSupport.asOwner()) {
            connection.setAutoCommit(false);
            String entryId = PostgresSupport.id("je");
            String cad = PostgresSupport.account(connection, "CAD");
            String usd = PostgresSupport.account(connection, "USD");
            insertEntry(connection, entryId);
            insertPosting(connection, entryId, cad, "CAD", "POSTED", 100);

            // the entry balances per currency, so the only rule left to break is the account's own currency
            SQLException failure = assertThrows(SQLException.class,
                    () -> insertPosting(connection, entryId, usd, "CAD", "POSTED", -100));

            assertEquals("23503", failure.getSQLState(), failure.getMessage());
            assertTrue(failure.getMessage().contains("postings_account_id_currency_fkey"), failure.getMessage());
        }
    }

    private static void insertEntry(Connection connection, String entryId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO journal_entries (id, type, description, effective_at)
                VALUES (?, 'TRANSFER', 'raw insert', now())
                """)) {
            statement.setString(1, entryId);
            statement.executeUpdate();
        }
    }

    private static void insertPosting(Connection connection, String entryId, String accountId, String currency,
                                      String layer, long amountMinor) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO postings (id, entry_id, account_id, currency, layer, amount_minor, effective_at)
                VALUES (?, ?, ?, ?, ?, ?, now())
                """)) {
            statement.setString(1, PostgresSupport.id("pst"));
            statement.setString(2, entryId);
            statement.setString(3, accountId);
            statement.setString(4, currency);
            statement.setString(5, layer);
            statement.setLong(6, amountMinor);
            statement.executeUpdate();
        }
    }
}
