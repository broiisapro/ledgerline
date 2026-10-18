package dev.ledgerline.db;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * One PostgreSQL container for the whole integration test JVM, started with the same roles script
 * compose mounts and migrated by Flyway as {@code ledgerline_owner}.
 *
 * <p>The container binds a random host port (decision G8) and both connections use the same
 * database: {@link #asOwner()} is the migration role, {@link #asApp()} is what the application
 * runs as, which is the role whose grants the tests have to prove.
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
        applyCiLimits(POSTGRES);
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

    /**
     * CI resource policy (decision K27): when {@code LEDGERLINE_CI_CPUS} is set the container is
     * capped to that many CPUs, and when {@code GITHUB_RUN_ID} is set it carries the
     * {@code ledgerline.ci.run} label so the workflow's cleanup step removes only the containers a
     * single CI run started (this Docker daemon is shared by every agent and job on the machine).
     */
    private static void applyCiLimits(PostgreSQLContainer container) {
        String cpus = System.getenv("LEDGERLINE_CI_CPUS");
        String runId = System.getenv("GITHUB_RUN_ID");
        if (cpus != null) {
            long nanoCpus = Long.parseLong(cpus) * 1_000_000_000L;
            container.withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withNanoCPUs(nanoCpus));
        }
        if (runId != null) {
            container.withLabel("ledgerline.ci.run", runId);
        }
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
}
