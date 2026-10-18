// ll.property-test: the two property-testing tiers.
//
// Property tests are JUnit 6 tests tagged `property` (JUnit tag, not a source
// set, so they can live next to the code they exercise). The `test` task runs
// everything except that tag; the two tasks below run only tagged tests:
//
//   propertyTest        PR tier, >= 100k operations, wired into `check`
//   propertyTestNightly nightly tier, >= 1M operations, never wired into `check`
//
// Both forward -Pledgerline.prop.ops and -Pledgerline.prop.seed as the system
// properties of the same name, with per-tier defaults.

import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
    id("ll.java")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

dependencies {
    "testImplementation"(libs.findLibrary("jetcheck").get())
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("property")
    }
}

val defaultOps = providers.gradleProperty("ledgerline.prop.ops")
val defaultSeed = providers.gradleProperty("ledgerline.prop.seed").getOrElse("1")

fun Test.configurePropertyTier(ops: String, description: String) {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    this.description = description
    useJUnitPlatform {
        includeTags("property")
    }
    testClassesDirs = sourceSets.getByName("test").output.classesDirs
    classpath = sourceSets.getByName("test").runtimeClasspath
    systemProperty("ledgerline.prop.ops", defaultOps.getOrElse(ops))
    systemProperty("ledgerline.prop.seed", defaultSeed)
    shouldRunAfter(tasks.named("test"))
    maxHeapSize = "1024m"
    // The suite's definition of done quotes the `PROPERTY RUN: …` lines, so the property tiers
    // always print their standard output (this overrides ll.java's showStandardStreams = false)
    // and always execute: an up-to-date or cache-restored task would be silent.
    testLogging {
        showStandardStreams = true
    }
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}

val propertyTest = tasks.register<Test>("propertyTest") {
    configurePropertyTier("100000", "Property tests, PR tier (>= 100000 operations).")
}

val propertyTestNightly = tasks.register<Test>("propertyTestNightly") {
    configurePropertyTier("1000000", "Property tests, nightly tier (>= 1000000 operations).")
}

tasks.named("check") {
    dependsOn(propertyTest)
}
