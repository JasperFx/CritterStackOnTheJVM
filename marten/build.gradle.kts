// marten (net.jasperfx.marten): the event store and document database (the Marten role), built on the Weasel-like library: Marten-shaped storage operations (document
// upserts, quick append, stream version checks) and the aggregate handler pipeline (spike 2 Q1).
plugins {
    kotlin("jvm")
    `java-test-fixtures`
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

dependencies {
    api(project(":jasperfx"))
    api(project(":weasel"))
    implementation("org.slf4j:slf4j-nop:2.0.17")

    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // Marten-shaped test fixtures (Fixtures, Matrix, Accounts) on top of weasel's database plumbing; used by :critterstack-spring, :critterstack-spring-modulith and :spikes.
    testFixturesApi(testFixtures(project(":weasel")))
}

tasks.test {
    useJUnitPlatform()
    // -PskipDisruptive leaves out the tests that inject Toxiproxy toxics or restart or disconnect the spike containers
    if (project.hasProperty("skipDisruptive")) useJUnitPlatform { excludeTags("disruptive") }
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStandardStreams = false }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir // build/spike-results stays at the root
}
