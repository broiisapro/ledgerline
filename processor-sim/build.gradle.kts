plugins {
    // Simulated card processor and bank rail (library + Spring Boot app).
    id("ll.spring-app")
}

dependencies {
    implementation(project(":ledger-core"))
    implementation(libs.spring.boot.starter.webmvc)
}
