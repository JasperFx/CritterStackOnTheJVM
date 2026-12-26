// marten (net.jasperfx.marten): the event store and document database (the Marten role), built on the Weasel-like library: Marten-shaped storage operations (document
// upserts, quick append, stream version checks) and the aggregate handler pipeline (spike 2 Q1).
plugins {
    kotlin("jvm")
    `java-test-fixtures`
    // Tests only (#8): the conventional aggregates of the ported event tests and compliance suites get their evolvers
    // from the KSP processor, as an application's would. The library itself is compiled without it.
    id("com.google.devtools.ksp")
}

repositories { mavenCentral() }

kotlin {
    jvmToolchain(25)
}

dependencies {
    api(project(":jasperfx"))
    api(project(":weasel"))
    implementation("org.slf4j:slf4j-nop:2.0.17")

    // JSON (#31, docs/marten/JSON.md): Jackson 3, the line Spring Boot 4 ships. databind is api because a store's
    // settings take a JacksonModule and the application annotates its own types; the Kotlin module is the store's own.
    api(platform("tools.jackson:jackson-bom:3.1.9"))
    api("tools.jackson.core:jackson-databind")
    implementation("tools.jackson.module:jackson-module-kotlin")

    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    kspTest(project(":jasperfx-ksp"))
    // #46: an aggregate of the tests with a suspend handler, or one that takes a session, gets a generated
    // SuspendEvolver, which is in jasperfx-kotlin. The library itself runs it as jasperfx's AsyncEvolver and has no
    // coroutine dependency.
    testImplementation(project(":jasperfx-kotlin"))

    // Marten-shaped test fixtures (Fixtures, Matrix, Accounts) on top of weasel's database plumbing; used by :critterstack-spring, :critterstack-spring-modulith and :spikes.
    testFixturesApi(testFixtures(project(":weasel")))
    // #35: the port's own tests run on the test-support module, and these fixtures provide its TestDatabase
    testFixturesApi(project(":marten-test"))
}

tasks.test {
    useJUnitPlatform()
    // -PskipDisruptive leaves out the tests that inject Toxiproxy toxics or restart or disconnect the spike containers
    if (project.hasProperty("skipDisruptive")) useJUnitPlatform { excludeTags("disruptive") }
    val lanes = rootProject.extra["suiteLanes"] as Int // -PtestLanes (#25): test JVMs side by side, a database each
    maxParallelForks = lanes
    systemProperty("spike.lanes", lanes)
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStandardStreams = false }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir // build/spike-results stays at the root
}
