plugins {
    // Pure Java domain module (PRD section 9): JDK only, no Spring, no jOOQ.
    id("ll.java")
    id("java-test-fixtures")
    id("ll.property-test")
}

dependencies {
    // jetCheck is already on the test classpath through ll.property-test; the fixtures also use its
    // generators, so they need it on their own compile and runtime classpaths (Epic 06).
    testFixturesImplementation(libs.jetcheck)
}
