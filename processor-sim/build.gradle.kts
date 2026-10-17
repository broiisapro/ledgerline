plugins {
    // Simulated card processor and bank rail: an engine library plus a small Spring Boot app.
    id("ll.spring-app")
}

dependencies {
    implementation(project(":ledger-core"))
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.starter.validation)
}
