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

    // Modular Boot 4 starters: web, validation, jOOQ, Flyway, actuator and metrics.
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.validation)
    implementation(libs.spring.boot.starter.jooq)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.flyway.postgresql)
    implementation(libs.postgresql)
    implementation(libs.jackson.databind)
    implementation(libs.micrometer.registry.prometheus)

    testImplementation(libs.archunit.junit5)

    integrationTestImplementation(libs.spring.boot.testcontainers)
    integrationTestImplementation(libs.spring.boot.starter.webmvc.test)
    integrationTestImplementation(libs.spring.boot.starter.jooq.test)
    integrationTestImplementation(libs.spring.boot.starter.flyway.test)
}
