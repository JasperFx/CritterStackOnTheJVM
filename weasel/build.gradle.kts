// weasel (net.jasperfx.weasel): the Weasel-like library. Jeremy on #2: "Any low level jdbc code should go in the Weasel like
// library". So: command building (CommandBuilder, pooled binary array parameters), batched execution with
// per-statement result dispatch (UnitOfWork, BatchExecutor, BatchedQuery), connection and transaction phases, the
// SQLSTATE classifiers and the inline retry loop (spike 1), and, later, database migrations.
plugins {
    kotlin("jvm")
    `java-test-fixtures`
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

// HikariCP is OPTIONAL (#10): weasel needs only javax.sql.DataSource, and a framework (Spring Boot, Quarkus/Agroal)
// brings its own pool. The `hikari` feature puts Hikari on main's compile classpath only (compileOnly-equivalent) and
// publishes it as an optional capability (net.jasperfx:weasel-hikari; Maven <optional>), so nobody inherits it.
// `HikariDataSources` is the one place that uses it, guarded by a classpath check.
java {
    registerFeature("hikari") { usingSourceSet(sourceSets["main"]) }
}

dependencies {
    // The internal read-mostly lookups (net.jasperfx.internal, #27). jasperfx is pure Java with no dependencies, and
    // Weasel.Core references JasperFx on .NET too.
    implementation(project(":jasperfx"))
    api("org.postgresql:postgresql:42.7.15")
    "hikariApi"("com.zaxxer:HikariCP:7.1.0")

    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation(testFixtures(project(":weasel")))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // Database test plumbing (Db, Toxi, WireCounter, Results, spike-schema.sql), shared with marten, the critterstack-spring modules and spikes.
    testFixturesApi("org.postgresql:postgresql:42.7.15")
    testFixturesApi("com.zaxxer:HikariCP:7.1.0")
    testFixturesApi("eu.rekawek.toxiproxy:toxiproxy-java:2.1.11")
}

tasks.test {
    useJUnitPlatform()
    // -PskipDisruptive leaves out the tests that inject Toxiproxy toxics or restart or disconnect the spike containers
    if (project.hasProperty("skipDisruptive")) useJUnitPlatform { excludeTags("disruptive") }
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    maxParallelForks = 1
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir
}
