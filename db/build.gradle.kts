plugins {
    id("ll.java")
    id("ll.integration-test")
}

dependencies {
    // jOOQ and Flyway versions are managed by the Spring Boot BOM (applied by ll.java).
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.jooq)
}
