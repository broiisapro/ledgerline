pluginManagement {
    // Convention plugins ll.java, ll.spring-app, ll.integration-test and
    // ll.property-test live in build-logic and are consumed by every module.
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    // Pins and auto-provisions the JDK 25 toolchain, including on CI runners
    // that have no JAVA_HOME configured (decision S1).
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "ledgerline"

include("ledger-core")
include("db")
include("processor-sim")
include("api")
include("loadtest")
