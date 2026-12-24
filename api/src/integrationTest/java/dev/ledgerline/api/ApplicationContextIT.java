package dev.ledgerline.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ledgerline.api.common.IdGenerator;
import dev.ledgerline.api.common.TransactionHelper;
import dev.ledgerline.api.ledger.JooqLedgerService;
import dev.ledgerline.api.ledger.LedgerWriter;
import dev.ledgerline.core.LedgerService;
import dev.ledgerline.db.jooq.DefaultSchema;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.jooq.Table;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Boots the whole application against the Testcontainers PostgreSQL of {@link PostgresIT} and proves
 * the two things the foundation must get right: the application runs as {@code ledgerline_app} and
 * the migrations ran as {@code ledgerline_owner}.
 */
class ApplicationContextIT extends PostgresIT {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private LedgerWriter ledgerWriter;

    @Autowired
    private Clock clock;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private TransactionHelper transactions;

    @Test
    void theApplicationConnectsAsTheApplicationRole() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            assertEquals(APP_USER, connection.getMetaData().getUserName(),
                    "the app must connect as the DML-only role, never as the schema owner");
            assertEquals(APP_USER, jdbc.queryForObject("select current_user", String.class));
        }
    }

    @Test
    void flywayAppliedTheBaselineAsTheOwnerRole() throws SQLException {
        // the application role has no SELECT on flyway_schema_history, which is itself part of the
        // grants under test, so the history is read as the owner
        try (Connection owner = PostgresIT.asOwner();
             Statement statement = owner.createStatement();
             ResultSet rows = statement.executeQuery(
                     "select installed_by from flyway_schema_history order by installed_rank limit 1")) {
            assertTrue(rows.next(), "Flyway must have recorded the baseline migration");
            assertEquals(OWNER_USER, rows.getString("installed_by"),
                    "migrations run as the schema owner, never as the application role");
        }

        Set<String> generated = DefaultSchema.DEFAULT_SCHEMA.getTables().stream()
                .map(Table::getName)
                .collect(Collectors.toCollection(TreeSet::new));
        assertEquals(generated, new TreeSet<>(jdbc.queryForList(
                "select table_name from information_schema.tables where table_schema = 'public' "
                        + "and table_name <> 'flyway_schema_history'", String.class)),
                "the migrations and the committed database classes must describe the same tables");
    }

    @Test
    void theFrozenPortsAreBeans() {
        assertNotNull(ledgerService, "the LedgerService port must be injectable from the first commit");
        assertTrue(ledgerService instanceof JooqLedgerService);
        assertNotNull(ledgerWriter);
        assertNotNull(clock);
        assertNotNull(transactions);
        assertTrue(ids.accountId().value().startsWith("acct_"), "ids come from the injected clock and SecureRandom");
        assertTrue(ids.next("whd").startsWith("whd_"));
    }

    @Test
    void theTransactionHelperWrapsWorkInATransaction() {
        String currentUser = transactions.inTransaction(() -> jdbc.queryForObject("select current_user", String.class));

        assertEquals(APP_USER, currentUser);
    }
}
