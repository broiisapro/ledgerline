// ll.integration-test: adds an `integrationTest` source set and task.
//
// Integration tests run against real PostgreSQL in Testcontainers (random host
// ports, never fixed ones) with the Testcontainers BOM pinned in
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

// The pinned PostgreSQL image and the roles script compose mounts, so every
// module's integration tests start the same database as the local stack and cannot drift.
fun Test.configurePostgres() {
    maxHeapSize = "768m"
    systemProperty("ledgerline.postgres.image",
            "postgres:17.11-alpine@sha256:b0f9560a2de083e2cc7382e75f808c7381a32852a7ec49117deedb300e552b24")
    systemProperty("ledgerline.roles.script",
            rootProject.layout.projectDirectory.file("docker/postgres/init/01-roles.sql").asFile.absolutePath)
}

val integrationTestTask = tasks.register<Test>("integrationTest") {
    description = "Runs the integration tests (Testcontainers, real PostgreSQL)."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    shouldRunAfter(tasks.named("test"))
    configurePostgres()
    useJUnitPlatform {
        // `@Tag("slow")` tests are too expensive for the PR pipeline; they run in the nightly
        // tier below.
        excludeTags("slow")
    }
}

// The nightly complement of `integrationTest`: only the slow-tagged tests. It is deliberately not
// wired into `check`; `propertyTestNightly` (ll.property-test) depends on it, so the nightly
// command runs the 1M property tier and the slow tests together.
val slowTestTask = tasks.register<Test>("slowTest") {
    description = "Runs the slow-tagged integration tests (nightly tier)."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    shouldRunAfter(integrationTestTask)
    configurePostgres()
    useJUnitPlatform {
        includeTags("slow")
    }
}

// Switches for the suites that need more than PostgreSQL, or that repeat the suite another way:
//
//   -Pledgerline.streaming=true      runs the tests tagged `streaming` (they start a broker)
//   -Pledgerline.failover=true       runs the tests tagged `failover` (they start a second database)
//   -Pledgerline.concurrency=<name>  runs every test with that ledger concurrency strategy
//
// Each value also reaches the test JVM as a system property of the same name. With no switch the
// tagged tests are left out and the application's own defaults apply.
fun onOffSwitch(name: String): Boolean {
    val value = providers.gradleProperty(name).getOrElse("false")
    require(value == "true" || value == "false") { "-P$name must be true or false, not '$value'" }
    return value == "true"
}

val taggedSuites = listOf("streaming", "failover").associateWith { onOffSwitch("ledgerline.$it") }
val concurrencyStrategies = listOf("optimistic", "serializable", "pessimistic")
val concurrency = providers.gradleProperty("ledgerline.concurrency").orNull
require(concurrency == null || concurrency in concurrencyStrategies) {
    "-Pledgerline.concurrency must be one of $concurrencyStrategies, not '$concurrency'"
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform {
        taggedSuites.filterValues { on -> !on }.keys.forEach { excludeTags(it) }
    }
    taggedSuites.forEach { (suite, on) -> systemProperty("ledgerline.$suite", on.toString()) }
    if (concurrency != null) {
        systemProperty("ledgerline.concurrency", concurrency)
        // the property the application reads
        systemProperty("ledgerline.ledger.concurrency", concurrency)
    }
}

integrationTestTask.configure {
    val messages = taggedSuites.filterValues { on -> !on }.keys
        .map { "Tests tagged '$it' are left out; run them with -Pledgerline.$it=true" }
    doFirst { messages.forEach { logger.lifecycle(it) } }
}

tasks.matching { it.name == "propertyTestNightly" }.configureEach {
    dependsOn(slowTestTask)
}

tasks.named("check") {
    dependsOn(integrationTestTask)
}
