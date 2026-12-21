// CritterStack.Storage: the Marten role. Spike 1's CommandBuilder, composite execution (UnitOfWork, BatchExecutor,
// BatchedQuery) and the retry loop with its SQLSTATE classifiers live here (decided on #2: they are pgJDBC-specific).
plugins {
    kotlin("jvm")
    `java-test-fixtures`
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

dependencies {
    api(project(":core"))
    api(project(":migrations"))
    api("org.postgresql:postgresql:42.7.15")
    api("com.zaxxer:HikariCP:7.1.0")
    implementation("org.slf4j:slf4j-nop:2.0.17")

    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // Shared test infrastructure (Db, Toxi, WireCounter, Results, Fixtures, Matrix), also used by :spring and :spikes.
    testFixturesApi("org.postgresql:postgresql:42.7.15")
    testFixturesApi("com.zaxxer:HikariCP:7.1.0")
    testFixturesApi("eu.rekawek.toxiproxy:toxiproxy-java:2.1.11")
}

tasks.test {
    useJUnitPlatform()
    // -PskipDisruptive leaves out the tests that restart or disconnect the spike containers
    if (project.hasProperty("skipDisruptive")) useJUnitPlatform { excludeTags("disruptive") }
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStandardStreams = false }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir // build/spike-results stays at the root
}
