// The root project has no sources: every package is a module (see settings.gradle.kts).
plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("me.champeau.jmh") version "0.7.4" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
}

// Issue #17: the Maven group id. Every artifact is net.jasperfx:<module>.
allprojects { group = "net.jasperfx" }

// The supported Spring Modulith versions, one per minor (#13). The first is what the modules compile with and their `test`
// runs on; `modulithCompatibilityTest` runs the same tests on each of the others. To support a minor, add its line.
extra["modulithVersions"] = listOf(
    "2.2.0",
) + listOfNotNull(providers.gradleProperty("modulithVersion").orNull)
val modulithProjects = listOf(":critterstack-spring-modulith", ":critterstack-spring-boot-starter-modulith")

tasks.register("modulithCompatibilityTest") {
    group = "verification"
    description = "The Spring Modulith integration on every supported Modulith: its rows, its repository, its settings (#13)."
    dependsOn(modulithProjects.map { "$it:modulithCompatibilityTest" })
}

// CI's two test runs (issue #3), and their stable local entry points. Owner direction: the low-level database code
// keeps a test run of its own, whatever its module ends up being called or wherever its code moves. Today that code is
// the `weasel` module; when it moves, change the list here and nothing else.
val databaseLayerProjects = listOf(":weasel")
extra["databaseLayerProjects"] = databaseLayerProjects // read by gradle/local-gate.gradle.kts

tasks.register("databaseLayerTest") {
    group = "verification"
    description = "Tests of the low-level database code: command building, batched execution, retries, migrations."
    dependsOn(databaseLayerProjects.map { "$it:test" })
}

// The interop harness (issue #24): the checks against released .NET Marten. `interopTest` is its stable entry point.
// It is also part of `modulesTest`, because schema parity is worth guarding on every push. It is the slowest suite there:
// 9 to 10 minutes in localGate's four lanes, 25 to 35 in one JVM (measured with 4 cores, #25). Where there is no .NET SDK
// it is skipped with a message and fails nothing (interop/README.md).
val interopProjects = listOf(":interop")

tasks.register("interopTest") {
    group = "verification"
    description = "The interop harness: schema parity and both directions of reads and writes against released .NET Marten (#24)."
    dependsOn(interopProjects.map { "$it:test" })
}

tasks.register("modulesTest") {
    group = "verification"
    description = "Every other module's tests (everything but databaseLayerTest's)."
    dependsOn(subprojects.map { it.path }.filter { it !in databaseLayerProjects }.map { "$it:test" })
    dependsOn("modulithCompatibilityTest")
}

// Issue #1's build gate (SQL injection by construction). CI runs it as its own job; `check` runs it too.
val sqlGateDirs = listOf("jasperfx", "jasperfx-kotlin", "jasperfx-ksp", "jasperfx-ksp-it", "jasperfx-javac-it", "marten-javac-it", "weasel", "marten", "marten-test", "critterstack-spring", "critterstack-spring-modulith", "critterstack-spring-boot-autoconfigure", "critterstack-spring-boot-sample", "critterstack-spring-boot-starter-modulith", "critterstack-spring-boot-sample-modulith", "critterstack-micrometer", "spikes", "interop")
    .flatMap { m -> listOf("main", "test", "testFixtures", "jmh").map { "$m/src/$it" } }
tasks.register<JavaExec>("sqlInjectionGate") {
    group = "verification"
    description = "Fails on SQL built from runtime values: templates, concatenation, quoted splices, variable appends (#1)."
    val gate = project(":sql-gate")
    dependsOn(":sql-gate:classes")
    classpath = files(gate.layout.buildDirectory.dir("classes/kotlin/main"), gate.configurations.getByName("runtimeClasspath"))
    mainClass.set("net.jasperfx.sqlgate.SqlInjectionGateKt")
    args(listOf(rootDir.absolutePath, file("config/sql-gate-allowlist.txt").absolutePath) + sqlGateDirs.map { file(it).absolutePath })
    inputs.files(sqlGateDirs.map { fileTree(it) })
}

// Issue #25: -PtestLanes=4 runs :marten:test and :interop:test in up to four test JVMs, each with a database of its own
// (Lanes.kt in weasel's test fixtures). One JVM without it, and always when the disruptive tests are included: those
// restart containers and add faults that every lane would feel.
extra["suiteLanes"] = providers.gradleProperty("testLanes").orNull.let { asked ->
    val lanes = if (asked == null) 1 else requireNotNull(asked.toIntOrNull()?.takeIf { it >= 1 }) { "-PtestLanes takes a number from 1, not '$asked'" }
    if (hasProperty("skipDisruptive")) lanes else 1
}

// Issue #25: everything a push is checked with, in one command.
apply(from = "gradle/local-gate.gradle.kts")
