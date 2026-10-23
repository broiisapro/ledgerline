package dev.ledgerline.api;

import java.nio.file.Path;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Base class for the API's integration tests (PRD section 9): one PostgreSQL container for the whole
 * test JVM, started with the same roles script compose mounts and the same pinned image.
 *
 * <p>{@code @ServiceConnection} is deliberately not used. It wires a single connection as the
 * container's superuser, and this application needs two roles: Flyway migrates as
 * {@code ledgerline_owner} (which owns the schema) while the application's datasource connects as
 * {@code ledgerline_app} (which has DML rights only, and no UPDATE/DELETE/TRUNCATE on the journal).
 * Wiring both through {@link DynamicPropertySource} is the only way to express that, and it also
 * means {@code spring.datasource.*} in the tests is exactly what the roles require.
 */
@SpringBootTest(properties = {
        // Background workers poll a database shared by every integration test class in the JVM, so
        // they are off by default: tests that exercise them drive the worker beans directly
        // (OutboxRelay.relayBatch, WebhookDispatcher.dispatchDue). A test that needs a worker on can
        // re-enable it with its own property source.
        "ledgerline.outbox.relay.enabled=false",
        "ledgerline.webhooks.dispatcher.enabled=false",
        "ledgerline.payments.recovery.enabled=false",
        "ledgerline.recon.scheduler.enabled=false",
        // The payout scheduler is a background writer too: tests drive PayoutScheduler.runDue
        // directly. A tick while a recon test has moved the simulated clock creates a payout whose
        // bank reference reaches that test's settlement file before the ledger sees it, which is a
        // MISSING_IN_LEDGER break nobody asked for.
        "ledgerline.payouts.scheduler.enabled=false",
        // Decision K28: every cached test context holds its own pool and the one container's
        // connection budget is finite, so integration pools are capped instead of defaulting to 10.
        "spring.datasource.hikari.maximum-pool-size=4",
})
public abstract class PostgresIT {

    static final String OWNER_USER = "ledgerline_owner";
    static final String OWNER_PASSWORD = "ledgerline_owner_it";
    static final String APP_USER = "ledgerline_app";
    static final String APP_PASSWORD = "ledgerline_app_it";
    static final String DATABASE = "ledgerline";

    private static final PostgreSQLContainer POSTGRES = startPostgres();

    private static PostgreSQLContainer startPostgres() {
        String image = System.getProperty("ledgerline.postgres.image");
        String rolesScript = System.getProperty("ledgerline.roles.script");
        if (image == null || rolesScript == null) {
            throw new IllegalStateException("the integrationTest task must set ledgerline.postgres.image and "
                    + "ledgerline.roles.script (see the ll.integration-test convention plugin)");
        }
        PostgreSQLContainer container = new PostgreSQLContainer(
                DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"))
                .withEnv("LEDGERLINE_DB_OWNER_PASSWORD", OWNER_PASSWORD)
                .withEnv("LEDGERLINE_DB_APP_PASSWORD", APP_PASSWORD)
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of(rolesScript)),
                        "/docker-entrypoint-initdb.d/01-roles.sql");
        applyCiLimits(container);
        container.start();
        Runtime.getRuntime().addShutdownHook(new Thread(container::stop));
        return container;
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

    @DynamicPropertySource
    static void ledgerlineDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PostgresIT::jdbcUrl);
        registry.add("spring.datasource.username", () -> APP_USER);
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("spring.flyway.url", PostgresIT::jdbcUrl);
        registry.add("spring.flyway.user", () -> OWNER_USER);
        registry.add("spring.flyway.password", () -> OWNER_PASSWORD);
    }

    static String jdbcUrl() {
        return "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(),
                POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT), DATABASE);
    }

    /** A connection as the migration role, for asserting what only it can see (Flyway's history). */
    static java.sql.Connection asOwner() throws java.sql.SQLException {
        return java.sql.DriverManager.getConnection(jdbcUrl(), OWNER_USER, OWNER_PASSWORD);
    }
}
