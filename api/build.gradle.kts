plugins {
    // Spring Boot application: HTTP, persistence and workers (PRD section 9).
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
    integrationTestImplementation(libs.openapi.request.validator.mockmvc)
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

// The built dashboard is served from the same origin as the API (decision K6): Dockerfile.api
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
