plugins {
    // Spring Boot application: HTTP, persistence and workers (PRD section 9).
    id("ll.spring-app")
}

dependencies {
    implementation(project(":ledger-core"))
    implementation(project(":db"))
    implementation(libs.spring.boot.starter.webmvc)
}
