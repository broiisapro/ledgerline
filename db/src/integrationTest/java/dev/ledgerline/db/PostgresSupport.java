package dev.ledgerline.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * One PostgreSQL container for the whole integration test JVM, started with the same roles script
 * compose mounts and migrated by Flyway as {@code ledgerline_owner}.
 *
 * <p>The container binds a random host port, so parallel runs never collide, and both connections
 * use the same database: {@link #asOwner()} is the migration role, {@link #asApp()} is what the
 * application runs as, which is the role whose grants the tests have to prove.
 */
final class PostgresSupport {

    static final String OWNER_USER = "ledgerline_owner";
    static final String OWNER_PASSWORD = "ledgerline_owner_it";
    static final String APP_USER = "ledgerline_app";
    static final String APP_PASSWORD = "ledgerline_app_it";
    static final String DATABASE = "ledgerline";

    private static final PostgreSQLContainer POSTGRES;

    static {
        String image = System.getProperty("ledgerline.postgres.image");
        String rolesScript = System.getProperty("ledgerline.roles.script");
        if (image == null || rolesScript == null) {
            throw new IllegalStateException("the integrationTest task must set ledgerline.postgres.image "
                    + "and ledgerline.roles.script (see db/build.gradle.kts)");
        }
        POSTGRES = new PostgreSQLContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"))
                .withEnv("LEDGERLINE_DB_OWNER_PASSWORD", OWNER_PASSWORD)
                .withEnv("LEDGERLINE_DB_APP_PASSWORD", APP_PASSWORD)
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of(rolesScript)),
                        "/docker-entrypoint-initdb.d/01-roles.sql");
        POSTGRES.start();
        Runtime.getRuntime().addShutdownHook(new Thread(POSTGRES::stop));
        var result = Flyway.configure()
                .dataSource(url(), OWNER_USER, OWNER_PASSWORD)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        if (result.migrationsExecuted < 1) {
            throw new IllegalStateException("expected Flyway to apply the baseline migration");
        }
    }

    private PostgresSupport() {
    }

    /** A connection as {@code ledgerline_owner}: owns the schema, runs migrations, can mutate anything. */
    static Connection asOwner() throws SQLException {
        return DriverManager.getConnection(url(), OWNER_USER, OWNER_PASSWORD);
    }

    /** A connection as {@code ledgerline_app}: DML only, no UPDATE/DELETE/TRUNCATE on the journal. */
    static Connection asApp() throws SQLException {
        return DriverManager.getConnection(url(), APP_USER, APP_PASSWORD);
    }

    private static String url() {
        return "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(),
                POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT), DATABASE);
    }

    /** A unique, readable id for test rows; the schema stores ids as text. */
    static String id(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** Creates a system account and returns its id. */
    static String account(Connection connection, String currency) throws SQLException {
        String id = id("acct");
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO accounts (id, code, type, currency, name)
                    VALUES ('%s', 'test_%s', 'ASSET', '%s', 'test account')
                    """.formatted(id, id.substring(id.length() - 8), currency));
        }
        return id;
    }

    /** Inserts a committed, balanced two-posting entry as the owner and returns its id. */
    static String balancedEntry() throws SQLException {
        String entryId = id("je");
        try (Connection connection = asOwner()) {
            connection.setAutoCommit(false);
            String debit = account(connection, "CAD");
            String credit = account(connection, "CAD");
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
                statement.setString(1, id("pst"));
                statement.setString(2, entryId);
                statement.setString(3, debit);
                statement.setLong(4, 250);
                statement.executeUpdate();
                statement.setString(1, id("pst"));
                statement.setString(3, credit);
                statement.setLong(4, -250);
                statement.executeUpdate();
            }
            connection.commit();
        }
        return entryId;
    }

    /** Creates a merchant and returns its id. */
    static String merchant(Connection connection) throws SQLException {
        String id = id("mch");
        execute(connection, "INSERT INTO merchants (id, name) VALUES (?, 'test merchant')", id);
        return id;
    }

    /** Creates a payment intent of 25.00 CAD and returns its id. */
    static String paymentIntent(Connection connection, String merchantId) throws SQLException {
        String id = id("pi");
        execute(connection, "INSERT INTO payment_intents (id, merchant_id, amount_minor, currency) "
                + "VALUES (?, ?, 2500, 'CAD')", id, merchantId);
        return id;
    }

    /** Runs one statement with positional parameters and returns the number of rows it changed. */
    static int execute(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            return statement.executeUpdate();
        }
    }

    /** Asserts that the database refuses a statement with the given SQLSTATE. */
    static void assertRefused(String sqlState, Connection connection, String sql, Object... parameters) {
        SQLException failure = assertThrows(SQLException.class, () -> execute(connection, sql, parameters));
        assertEquals(sqlState, failure.getSQLState(), failure.getMessage());
    }

    /** The table privileges {@code ledgerline_app} holds, in alphabetical order. */
    static List<String> appPrivileges(String table) throws SQLException {
        List<String> privileges = new ArrayList<>();
        try (Connection connection = asOwner();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT p.name
                       FROM unnest(ARRAY['DELETE', 'INSERT', 'REFERENCES', 'SELECT', 'TRIGGER', 'TRUNCATE', 'UPDATE'])
                            AS p (name)
                      WHERE has_table_privilege(?, ?, p.name)
                      ORDER BY p.name
                     """)) {
            statement.setString(1, APP_USER);
            statement.setString(2, table);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    privileges.add(rows.getString(1));
                }
            }
        }
        return privileges;
    }
}
