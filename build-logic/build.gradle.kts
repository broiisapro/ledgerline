plugins {
    `kotlin-dsl`
}

dependencies {
    // Needed by ll.spring-app to apply the Spring Boot plugin. Versions come
    // from gradle/libs.versions.toml via the catalog imported in settings.
    implementation(libs.spring.boot.gradle.plugin)
}
