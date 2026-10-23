plugins {
    // Gatling Java-DSL load tests (FR-1.28) and the JSON summary writer.
    // `ll.java` applies the Java plugin first: io.gatling.gradle refuses to apply
    // before a language plugin is on the project. Verified on Gradle 9.8.1 with
    // the Java 25 toolchain (decision K7: the plugin works; no JavaExec fallback,
    // no toolchain 21).
    id("ll.java")
    alias(libs.plugins.gatling)
}

dependencies {
    // The plugin brings gatling-app, gatling-charts-highcharts and the Java DSL
    // (gatling-core-java) by default; the summary writer reads the run log with
    // the charts LogFileReader, so that artifact stays on the main classpath too.
    implementation(libs.gatling.charts.highcharts)
}

// `writeLoadSummary` reads the newest run's simulation.log and writes
// build/reports/summary.json plus the LOAD RESULT line. It runs after every
// gatlingRun (also when Gatling fails on an assertion, so the numbers are
// always recorded) and is never part of `check`.
val writeLoadSummary = tasks.register<JavaExec>("writeLoadSummary") {
    group = "verification"
    description = "Writes build/reports/summary.json and the LOAD RESULT line from the newest Gatling run."
    mainClass = "dev.ledgerline.load.LoadSummary"
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = projectDir
    argumentProviders.add {
        listOf(layout.buildDirectory.dir("reports/gatling").get().asFile.absolutePath)
    }
    // Gatling's log reader uses String internals that Java 25 closes by default.
    jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
}

tasks.named("gatlingRun") {
    finalizedBy(writeLoadSummary)
}

// `-Dledgerline.load.duration=short` is read by the build JVM; forward it to the simulation JVM
// so the same command line selects the 20-second development profile (LoadProfile).
tasks.named<io.gatling.gradle.GatlingRunTask>("gatlingRun") {
    val duration = providers.systemProperty("ledgerline.load.duration").getOrElse("full")
    systemProperties = (systemProperties ?: emptyMap<Any, Any>()) + mapOf("ledgerline.load.duration" to duration)
}
