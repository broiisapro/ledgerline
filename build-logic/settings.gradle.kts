// build-logic is an included build: it hosts the convention plugins that every
// module applies (ll.java, ll.spring-app, ll.integration-test, ll.property-test).
dependencyResolutionManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    // Import the single source of truth for versions from the main build.
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
