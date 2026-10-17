// ll.integration-test: adds an `integrationTest` source set and task.
//
// Integration tests run against real PostgreSQL in Testcontainers (random host
// ports, never fixed ones - decision G8) with the Testcontainers BOM pinned in
// the catalog. The task is wired into `check`.

import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
    id("ll.java")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

val integrationTest = sourceSets.create("integrationTest")

configurations.named(integrationTest.implementationConfigurationName) {
    extendsFrom(configurations.getByName("testImplementation"))
}
configurations.named(integrationTest.runtimeOnlyConfigurationName) {
    extendsFrom(configurations.getByName("testRuntimeOnly"))
}

// Unlike the built-in `test` source set, a custom source set does not see the main output on its
// own, so both its compile and runtime classpaths need it explicitly.
dependencies {
    add(integrationTest.implementationConfigurationName, sourceSets.getByName("main").output)
}

dependencies {
    "integrationTestImplementation"(platform(libs.findLibrary("testcontainers-bom").get()))
    "integrationTestImplementation"(libs.findLibrary("testcontainers-postgresql").get())
    "integrationTestImplementation"(libs.findLibrary("testcontainers-junit-jupiter").get())
}

val integrationTestTask = tasks.register<Test>("integrationTest") {
    description = "Runs the integration tests (Testcontainers, real PostgreSQL)."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    shouldRunAfter(tasks.named("test"))
    maxHeapSize = "768m"
    // The pinned PostgreSQL image (decision S10) and the roles script compose mounts, so every
    // module's integration tests start the same database as the local stack and cannot drift.
    systemProperty("ledgerline.postgres.image",
            "postgres:17.11-alpine@sha256:b0f9560a2de083e2cc7382e75f808c7381a32852a7ec49117deedb300e552b24")
    systemProperty("ledgerline.roles.script",
            rootProject.layout.projectDirectory.file("docker/postgres/init/01-roles.sql").asFile.absolutePath)
}

tasks.named("check") {
    dependsOn(integrationTestTask)
}
