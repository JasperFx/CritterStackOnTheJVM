// Spike-only code kept out of the packages: the pgJDBC internal-API experiment, the composite-caching experiment, the
// disruptive error matrix (restarts containers, cuts Toxiproxy), and spike 1's JMH benchmarks.
plugins {
    kotlin("jvm")
    id("me.champeau.jmh")
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

dependencies {
    implementation(project(":storage"))

    testImplementation(testFixtures(project(":storage")))
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    jmh(testFixtures(project(":storage"))) // the EndToEnd benchmark reads spike-schema.sql
    // Comparators for the retry-overhead benchmark only (never on the library's own path).
    jmh("io.github.resilience4j:resilience4j-retry:2.4.0")
    jmh("org.springframework:spring-core:7.1.1")
}

tasks.test {
    useJUnitPlatform()
    // -PskipDisruptive leaves out the tests that restart or disconnect the spike containers
    if (project.hasProperty("skipDisruptive")) useJUnitPlatform { excludeTags("disruptive") }
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStandardStreams = false }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir
}

jmh {
    // ./gradlew :spikes:jmh  (filter with -Pjmh.includes=Builder)
    profilers.set(listOf("gc"))
    jvmArgs.set(listOf("-Xms2g", "-Xmx2g"))
    resultFormat.set("JSON")
    (project.findProperty("jmh.includes") as String?)?.let { includes.set(listOf(it)) }
    (project.findProperty("jmh.fork") as String?)?.let { fork.set(it.toInt()) }
    (project.findProperty("jmh.wi") as String?)?.let { warmupIterations.set(it.toInt()) }
    (project.findProperty("jmh.i") as String?)?.let { iterations.set(it.toInt()) }
    (project.findProperty("jmh.profilers") as String?)?.let { profilers.set(it.split("|")) }
    (project.findProperty("jmh.jvmArgsAppend") as String?)?.let { jvmArgsAppend.set(it.split(" ")) }
    (project.findProperty("jmh.resultsFile") as String?)?.let { resultsFile.set(project.file(it)) }
}

// The experiments drive storage's internal seams (BatchExecutor.executePage, UnitOfWork.failures) on purpose: make
// storage a friend module of every compilation here rather than widen the library's API for them.
val storageJar = project(":storage").layout.buildDirectory.file("libs/storage.jar")
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    friendPaths.from(storageJar)
}
