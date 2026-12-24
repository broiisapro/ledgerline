plugins {
    // Spring Boot application: HTTP, persistence and workers.
    id("ll.spring-app")
    id("ll.integration-test")
    id("ll.property-test")
}

dependencies {
    implementation(project(":ledger-core"))
    implementation(project(":db"))
    implementation(project(":processor-sim"))

    // Modular Boot 4 starters: web, validation, jOOQ, Flyway, security, actuator and metrics.
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.validation)
    implementation(libs.spring.boot.starter.jooq)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.spring.boot.starter.security)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.flyway.postgresql)
    implementation(libs.postgresql)
    implementation(libs.jackson.databind)
    implementation(libs.micrometer.registry.prometheus)

    // The broker relay and the read-model consumers use the plain client, without a Spring layer.
    implementation(libs.kafka.clients)

    // Argon2id password hashing (FR-1.22) and the published API docs (FR-1.30).
    implementation(libs.bouncycastle)
    implementation(libs.springdoc.openapi.starter.webmvc.ui)

    testImplementation(libs.archunit.junit5)
    // The security test helpers are also on the integrationTest classpath, which extends this one.
    testImplementation(libs.spring.boot.starter.security.test)

    integrationTestImplementation(libs.spring.boot.testcontainers)
    integrationTestImplementation(libs.spring.boot.starter.webmvc.test)
    integrationTestImplementation(libs.spring.boot.starter.jooq.test)
    integrationTestImplementation(libs.spring.boot.starter.flyway.test)
    integrationTestImplementation(libs.awaitility)
    // Only the tests tagged `streaming` start a broker.
    integrationTestImplementation(libs.testcontainers.redpanda)
    integrationTestImplementation(libs.openapi.request.validator.mockmvc)
    // The Postgres tier of the FR-1.25 property suite runs from the integrationTest source set and
    // reuses ledger-core's generators, commands and harness; the fixtures export jetCheck (#84).
    integrationTestImplementation(testFixtures(project(":ledger-core")))
}

// The Postgres tier of the property suite needs Testcontainers, so its tests live in the
// integrationTest source set (tagged `property`). The two property tasks therefore run that source
// set's classes as well, with the same database environment the integrationTest task gets from
// ll.integration-test, and the integrationTest task skips the tag to avoid running them twice.
val integrationTestSourceSet = sourceSets.named("integrationTest")

tasks.named<Test>("integrationTest") {
    useJUnitPlatform {
        excludeTags("property")
    }
    // Hikari's minimumIdle defaults to maximumPoolSize, so every cached Spring context would hold
    // four idle connections for the whole suite. The suite's contexts now sit right at Postgres's
    // 100-slot budget and a loaded run exhausted it (`remaining connection slots are reserved`);
    // idle contexts keep none, so the peak follows actual concurrency instead of context count.
    systemProperty("spring.datasource.hikari.minimum-idle", "0")
}

tasks.withType<Test>().matching { it.name == "propertyTest" || it.name == "propertyTestNightly" }
    .configureEach {
    testClassesDirs = testClassesDirs + integrationTestSourceSet.get().output.classesDirs
    classpath = classpath + integrationTestSourceSet.get().runtimeClasspath
    // the same pinned image and roles script ll.integration-test sets, because PostgresIT starts
    // the container from these system properties
    systemProperty("ledgerline.postgres.image",
        "postgres:17.11-alpine@sha256:b0f9560a2de083e2cc7382e75f808c7381a32852a7ec49117deedb300e552b24")
    systemProperty("ledgerline.roles.script",
        rootProject.layout.projectDirectory.file("docker/postgres/init/01-roles.sql").asFile.absolutePath)
}

// The nightly command is `./gradlew :api:propertyTestNightly -Pledgerline.prop.ops=1000000`: it
// runs the Postgres tier here and delegates to ledger-core for the in-memory tier, so one command
// covers both (FR-1.25).
tasks.named<Test>("propertyTestNightly") {
    dependsOn(":ledger-core:propertyTestNightly")
}

// The Postgres tier gets its own budget: `ll.property-test` sets `ledgerline.prop.ops` to the
// tier's in-memory default (100,000 in the PR pipeline), and a Postgres operation is a round trip,
// so FR-1.25's Postgres budgets are 10,000 in the PR tier and 1,000,000 nightly. An explicit
// `-Pledgerline.prop.ops` still wins in both tiers.
val propertyOperations = providers.gradleProperty("ledgerline.prop.ops")
tasks.named<Test>("propertyTest") {
    systemProperty("ledgerline.prop.postgres.ops", propertyOperations.getOrElse("10000"))
}
tasks.named<Test>("propertyTestNightly") {
    systemProperty("ledgerline.prop.postgres.ops", propertyOperations.getOrElse("1000000"))
}

// The design-first contract is packaged from the repository's single copy at build time: no copy
// lives under api/. /openapi.yaml serves exactly these bytes and the dashboard's types come from
// the same file (FR-1.30).
tasks.named<ProcessResources>("processResources") {
    from(rootProject.layout.projectDirectory.dir("openapi")) {
        include("ledgerline.yaml")
        into("openapi")
    }
}

// The built dashboard is served from the same origin as the API: Dockerfile.api
// builds dashboard/dist in a Node stage and passes it in before this task runs, and the jar's
// static resources then carry index.html and the assets behind the SPA fallback in
// dev.ledgerline.api.web.SpaFallbackController. Without a built dist the task stays a no-op, so
// `./gradlew check` and CI are unaffected.
val dashboardDist = rootProject.layout.projectDirectory.dir("dashboard/dist")
if (dashboardDist.asFile.isDirectory) {
    tasks.named<Copy>("processResources") {
        from(dashboardDist) {
            into("static")
        }
    }
}
