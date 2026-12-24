plugins {
    id("ll.java")
    id("ll.integration-test")
}

dependencies {
    // jOOQ and Flyway versions are managed by the Spring Boot BOM (applied by ll.java).
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.jooq)
    implementation(libs.postgresql)
}

// The committed jOOQ classes are a source directory of the main source set, so a plain
// `./gradlew build` compiles them without Docker.
sourceSets.getByName("main").java.srcDir("src/generated/java")

// Generation is a separate source set with its own classpath: it needs a throwaway PostgreSQL
// (Testcontainers), Flyway and the jOOQ code generator, none of which belong on the app classpath.
val codegen = sourceSets.create("codegen")

configurations.named(codegen.implementationConfigurationName) {
    extendsFrom(configurations.getByName("implementation"))
}

dependencies {
    add(codegen.implementationConfigurationName, platform(libs.testcontainers.bom))
    add(codegen.implementationConfigurationName, libs.jooq.codegen)
    add(codegen.implementationConfigurationName, libs.testcontainers)
    add(codegen.implementationConfigurationName, libs.testcontainers.postgresql)
}

// The roles script and the image pin are shared with compose.yaml and the integration tests; the
// integration test task gets both from the ll.integration-test convention plugin.
val rolesScript = rootProject.layout.projectDirectory.file("docker/postgres/init/01-roles.sql")
val postgresImage = "postgres:17.11-alpine@sha256:e5d2edd28b1f8d40a0a6c0c9cdc545b19b56a0d5d88f94bc11a97d970d4700d0"

tasks.register<JavaExec>("jooqCodegen") {
    group = "build"
    description = "Regenerates the committed jOOQ classes from the migrations, using a throwaway PostgreSQL."
    classpath = codegen.runtimeClasspath
    mainClass.set("dev.ledgerline.db.codegen.JooqCodegen")
    systemProperty("ledgerline.migrations.dir", layout.projectDirectory.dir("src/main/resources/db/migration").asFile.absolutePath)
    systemProperty("ledgerline.generated.dir", layout.projectDirectory.dir("src/generated/java").asFile.absolutePath)
    systemProperty("ledgerline.roles.script", rolesScript.asFile.absolutePath)
    systemProperty("ledgerline.postgres.image", postgresImage)
    // PostgreSQL prints a timestamp default in the session's time zone, which the driver takes from
    // the JVM. A fixed zone gives the same output on every machine; this is the one the committed
    // classes were generated in.
    systemProperty("user.timezone", "America/Toronto")
}
