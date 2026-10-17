// ll.spring-app: convention for the Spring Boot applications (api, processor-sim).
//
// Dependency versions come from the Spring Boot BOM through Gradle's native
// platform support (`platform(libs.spring.boot.bom)`), not from the
// io.spring.dependency-management plugin: one mechanism, no hidden constraints.

import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
    id("ll.java")
    id("org.springframework.boot")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

dependencies {
    // The Spring Boot BOM platform is applied by ll.java.
    "testImplementation"(libs.findLibrary("spring-boot-starter-test").get())
}
