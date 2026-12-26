// critterstack-micrometer (net.jasperfx.critterstack.micrometer): the Micrometer integration (#15), framework-neutral.
// MicrometerStoreObserver adapts weasel's StoreObserver (#10) to observations and meters, EventAppendMetrics counts
// appended events under Marten's metric name, and TraceContextCorrelationSource starts a session with the ids of the
// current trace. No Spring: the starter (#12) wires these types from the beans it finds.
plugins {
    kotlin("jvm")
    id("me.champeau.jmh")
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

// Micrometer Tracing is OPTIONAL, as HikariCP is in weasel: an application that only wants metrics does not inherit it,
// and one that traces has it from its tracing bridge. TraceContextCorrelationSource is the one class that uses it.
java {
    registerFeature("tracing") { usingSourceSet(sourceSets["main"]) }
}

// The versions Spring Boot 4.2.1 manages (critterstack-spring-modulith's tests run on that Boot).
val micrometer = "1.18.1"
val micrometerTracing = "1.8.1"

dependencies {
    api(project(":marten"))
    api("io.micrometer:micrometer-observation:$micrometer")
    api("io.micrometer:micrometer-core:$micrometer")
    "tracingApi"("io.micrometer:micrometer-tracing:$micrometerTracing")

    testImplementation(testFixtures(project(":marten")))
    testImplementation("io.micrometer:micrometer-tracing:$micrometerTracing")
    // both tracing bridges: what a trace context says about its parent is the bridge's answer
    testImplementation("io.micrometer:micrometer-tracing-bridge-otel:$micrometerTracing")
    testImplementation("io.micrometer:micrometer-tracing-bridge-brave:$micrometerTracing")
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    jmhImplementation(testFixtures(project(":marten")))
    jmhImplementation("io.micrometer:micrometer-tracing:$micrometerTracing")
}

tasks.test {
    useJUnitPlatform()
    // -PskipDisruptive leaves out the tests that inject Toxiproxy toxics or restart or disconnect the spike containers
    if (project.hasProperty("skipDisruptive")) useJUnitPlatform { excludeTags("disruptive") }
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir
}

jmh {
    profilers.set(listOf("gc"))
    (project.findProperty("jmh.includes") as String?)?.let { includes.set(listOf(it)) }
    (project.findProperty("jmh.fork") as String?)?.let { fork.set(it.toInt()) }
    (project.findProperty("jmh.wi") as String?)?.let { warmupIterations.set(it.toInt()) }
    (project.findProperty("jmh.i") as String?)?.let { iterations.set(it.toInt()) }
}
