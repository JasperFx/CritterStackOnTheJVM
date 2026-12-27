// Spike-only code kept out of the packages: the pgJDBC internal-API experiment, the composite-caching experiment, the
// disruptive error matrix (restarts containers, cuts Toxiproxy), and spike 1's JMH benchmarks.
plugins {
    kotlin("jvm")
    id("me.champeau.jmh")
}

repositories {
    mavenCentral()
    // Capsule, a comparator in LookupBenchmark only (#27), is published to its authors' repository, not Maven Central.
    exclusiveContent {
        forRepository { maven("https://releases.usethesource.io/maven/") }
        filter { includeGroup("io.usethesource") }
    }
}

kotlin { jvmToolchain(25) }

// The sequence experiment (#54) runs a real session's unit of work through other executors, so it reads what is internal
// to marten and weasel. Only this module, which nobody depends on, may.
val storeClasses = configurations.compileClasspath.map { classpath ->
    classpath.incoming.artifactView {
        componentFilter { it is ProjectComponentIdentifier && (it.projectPath == ":marten" || it.projectPath == ":weasel") }
    }.files
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach { friendPaths.from(storeClasses) }

dependencies {
    implementation(project(":marten"))

    testImplementation(testFixtures(project(":marten")))
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0") // what a cancelled coroutine does (#52)
    testImplementation("tools.jackson.core:jackson-databind") // the answers of the .NET daemon (#53); marten's own version
    testImplementation("org.springframework:spring-jdbc:7.1.1") // its DataSource proxies, for what unwraps (#54)

    jmh(testFixtures(project(":marten"))) // the EndToEnd benchmark runs on the store of the pipeline's tests (PipelineStore)
    // Comparators for the retry-overhead benchmark only (never on the library's own path).
    jmh("io.github.resilience4j:resilience4j-retry:2.4.0")
    jmh("org.springframework:spring-core:7.1.1")
    // Comparators for the lookup benchmark only (#27): the two persistent hash tries.
    jmh("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.2")
    jmh("io.usethesource:capsule:0.7.2")
    // Comparators for the block benchmarks only (#52).
    jmh("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    jmh("org.jctools:jctools-core:4.0.7")
    jmh("com.lmax:disruptor:4.0.0")
    jmh("io.projectreactor:reactor-core:3.9.1")
}

// The daemon's prototype (#53) is written against marten's internal storage seams, as the daemon itself will be, and
// marten does not change for it: the Kotlin compiler treats marten as a friend of this module's sources.
val martenClasses = configurations.compileClasspath.map { classpath ->
    classpath.incoming.artifactView { componentFilter { it is ProjectComponentIdentifier && it.projectPath == ":marten" } }.files
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach { friendPaths.from(martenClasses) }

// -PpgjdbcAtRuntime=42.7.4 runs the tests on another driver than they were compiled against (#54): what a change of
// pgJDBC's internal classes does to code built on them
(project.findProperty("pgjdbcAtRuntime") as String?)?.let { version ->
    configurations.testRuntimeClasspath { resolutionStrategy.force("org.postgresql:postgresql:$version") }
}

tasks.test {
    useJUnitPlatform()
    // -PskipDisruptive leaves out the tests that inject Toxiproxy toxics or restart or disconnect the spike containers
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

// Marten's daemon and the prototype's on the same events (#53). Never beside a gate or another measurement
tasks.register<JavaExec>("daemonThroughput") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "net.jasperfx.spikes.daemon.DaemonThroughput"
    workingDir = rootProject.projectDir
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
}
