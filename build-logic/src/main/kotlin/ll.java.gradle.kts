// ll.java: the base convention for every Java module.
//
// - JDK 25 toolchain (auto-provisioned through the foojay resolver)
// - UTF-8 sources, `-parameters` (Spring needs constructor parameter names)
// - JUnit Platform via JUnit 6 (versions from the Spring Boot BOM)
// - dependency locking for all configurations
//
// Usage: `./gradlew resolveAndLockAll --write-locks` regenerates the committed
// gradle.lockfile of a module after its dependencies change.

import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    id("java-library")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-parameters")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

dependencies {
    // One BOM for every module: it contributes version constraints only (it is a
    // pom, so nothing is added to the runtime classpath) and keeps jOOQ, Flyway,
    // JUnit 6, Jackson 3, Testcontainers and Awaitility on the versions the Spring
    // Boot BOM defines. Pure-Java modules stay free of Spring code and artifacts.
    "implementation"(platform(libs.findLibrary("spring-boot-bom").get()))
    "testImplementation"(libs.findLibrary("junit-jupiter").get())
    "testRuntimeOnly"(libs.findLibrary("junit-platform-launcher").get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Keep the test JVMs small: modules test in parallel, next to their PostgreSQL containers.
    maxHeapSize = "512m"
    testLogging {
        events = setOf(TestLogEvent.FAILED, TestLogEvent.SKIPPED)
        exceptionFormat = TestExceptionFormat.FULL
        showStandardStreams = false
    }
}

dependencyLocking {
    lockAllConfigurations()
}

// Resolves every resolvable configuration so that `--write-locks` records all of
// them (the documented way to lock all configurations).
tasks.register("resolveAndLockAll") {
    description = "Resolves every resolvable configuration of this project, for use with --write-locks."
    group = "help"
    notCompatibleWithConfigurationCache("Filters configurations at execution time")
    doFirst {
        require(gradle.startParameter.isWriteDependencyLocks) {
            "Run this task with --write-locks: ./gradlew resolveAndLockAll --write-locks"
        }
        configurations.filter { it.isCanBeResolved }.forEach { it.resolve() }
    }
}

// Downloads the jars needed to compile and run this module, without compiling anything. The image
// builds run it in a layer of its own that only changes with the build files, so a source change
// downloads nothing.
tasks.register("downloadDependencies") {
    description = "Downloads the external jars of the compile and runtime classpaths."
    group = "help"
    val jars = listOf("compileClasspath", "annotationProcessor", "runtimeClasspath").map { name ->
        configurations.named(name).get().incoming
            .artifactView { componentFilter { it is ModuleComponentIdentifier } }
            .files
    }
    doLast {
        logger.lifecycle("{} jars ready", jars.flatMap { it.files }.distinct().size)
    }
}
