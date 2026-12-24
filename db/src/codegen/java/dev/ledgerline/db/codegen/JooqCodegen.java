package dev.ledgerline.db.codegen;

import java.nio.file.Path;
import org.flywaydb.core.Flyway;
import org.jooq.codegen.GenerationTool;
import org.jooq.meta.jaxb.Configuration;
import org.jooq.meta.jaxb.Database;
import org.jooq.meta.jaxb.Generate;
import org.jooq.meta.jaxb.Generator;
import org.jooq.meta.jaxb.Jdbc;
import org.jooq.meta.jaxb.Logging;
import org.jooq.meta.jaxb.Target;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Regenerates {@code db/src/generated/java} from the Flyway migrations, without a third-party
 * Gradle plugin: a throwaway PostgreSQL container, the same roles script compose uses, Flyway as
 * {@code ledgerline_owner}, then the jOOQ generator.
 *
 * <p>The output is committed and must be reproducible byte for byte: the generator is configured
 * without the {@code @Generated} annotation (which carries a timestamp) and only the schema is
 * read, so running it twice produces no diff.
 */
public final class JooqCodegen {

    static final String OWNER_USER = "ledgerline_owner";
    static final String OWNER_PASSWORD = "ledgerline_owner_codegen";
    static final String APP_PASSWORD = "ledgerline_app_codegen";
    static final String DATABASE = "ledgerline";
    static final String GENERATED_PACKAGE = "dev.ledgerline.db.jooq";

    private JooqCodegen() {
    }

    public static void main(String[] args) throws Exception {
        String migrationsDir = required("ledgerline.migrations.dir");
        String generatedDir = required("ledgerline.generated.dir");
        String rolesScript = required("ledgerline.roles.script");
        String image = required("ledgerline.postgres.image");

        try (PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse(image)
                // the pin carries a digest, which Testcontainers cannot recognise on its own
                .asCompatibleSubstituteFor("postgres"))
                .withEnv("LEDGERLINE_DB_OWNER_PASSWORD", OWNER_PASSWORD)
                .withEnv("LEDGERLINE_DB_APP_PASSWORD", APP_PASSWORD)
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of(rolesScript)),
                        "/docker-entrypoint-initdb.d/01-roles.sql")) {
            postgres.start();

            String jdbcUrl = "jdbc:postgresql://%s:%d/%s".formatted(postgres.getHost(),
                    postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT), DATABASE);
            var result = Flyway.configure()
                    .dataSource(jdbcUrl, OWNER_USER, OWNER_PASSWORD)
                    .locations("filesystem:" + migrationsDir)
                    // each area numbers its migrations in its own range, and they merge in any order
                    .outOfOrder(true)
                    .load()
                    .migrate();
            System.out.printf("Flyway applied %d migration(s) as %s%n", result.migrationsExecuted, OWNER_USER);

            new GenerationTool().run(new Configuration()
                    .withLogging(Logging.INFO)
                    .withJdbc(new Jdbc()
                            .withDriver("org.postgresql.Driver")
                            .withUrl(jdbcUrl)
                            .withUser(OWNER_USER)
                            .withPassword(OWNER_PASSWORD))
                    .withGenerator(new Generator()
                            .withName("org.jooq.codegen.JavaGenerator")
                            .withDatabase(new Database()
                                    .withInputSchema("public")
                                    .withOutputCatalogToDefault(true)
                                    .withOutputSchemaToDefault(true)
                                    // Flyway's own bookkeeping table is not part of the schema
                                    .withExcludes("flyway_schema_history"))
                            .withGenerate(new Generate()
                                    // a @Generated annotation would embed a timestamp and break
                                    // byte-identical regeneration
                                    .withGeneratedAnnotation(false)
                                    .withRecords(false)
                                    .withDaos(false)
                                    .withRelations(false))
                            .withTarget(new Target()
                                    .withPackageName(GENERATED_PACKAGE)
                                    .withDirectory(generatedDir))));

            System.out.printf("jOOQ classes written to %s%n", generatedDir);
        }
    }

    private static String required(String property) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("-D" + property + "=... is required");
        }
        return value;
    }
}
