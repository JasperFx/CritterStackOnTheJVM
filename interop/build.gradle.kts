// interop (issue #24): the interop harness. A .NET console on RELEASED Marten 10 (dotnet/MartenInterop, restored from
// nuget.org) and the JVM tests that drive it against the Compose databases: schema parity through weasel's diff,
// .NET writes and the JVM reads, the JVM writes and .NET reads. No main sources: everything here is a check.
//
// It needs a .NET SDK (10 or later) on the PATH. Where there is none, `dotnetBuild` and `test` are SKIPPED with a
// message, and nothing fails. See README.md.
plugins {
    kotlin("jvm")
    // #8: the conventional aggregates of the event-slice fixtures get their evolvers from the KSP processor
    id("com.google.devtools.ksp")
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

dependencies {
    testImplementation(project(":jasperfx"))
    testImplementation(project(":marten"))
    testImplementation(testFixtures(project(":marten"))) // and with it weasel's database plumbing (Db, Results)
    // Reads the console's answers and the stored JSON as trees. Binding to classes goes through the store's own
    // serializer (#31), which is Jackson 3 too.
    testImplementation("tools.jackson.core:jackson-databind:3.1.9")

    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    kspTest(project(":jasperfx-ksp"))
}

// ---- the .NET side ----------------------------------------------------------------------------------------------

val dotnetDir = layout.projectDirectory.dir("dotnet")
val dotnetProject = dotnetDir.dir("MartenInterop")
val dotnetDll = dotnetProject.file("bin/Release/net10.0/MartenInterop.dll")
val minimumSdkMajor = 10

/** The majors of the installed .NET SDKs; empty when there is no `dotnet` on the PATH. Asked once, when first needed. */
val dotnetSdkMajors: List<Int> by lazy {
    runCatching {
        val process = ProcessBuilder("dotnet", "--list-sdks").redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor()
        out.lines().mapNotNull { it.trim().substringBefore('.').toIntOrNull() }
    }.getOrDefault(emptyList())
}

fun dotnetUsable(): Boolean = dotnetSdkMajors.any { it >= minimumSdkMajor }

fun whyNoDotnet(): String =
    if (dotnetSdkMajors.isEmpty()) "no .NET SDK found on the PATH"
    else "the installed .NET SDKs (${dotnetSdkMajors.distinct().sorted().joinToString()}) are older than $minimumSdkMajor"

val skipMessage = "interop harness SKIPPED: %s. Install the .NET SDK $minimumSdkMajor or later (https://dot.net/download) " +
    "to run the .NET Marten interop checks; see interop/README.md."

val dotnetBuild = tasks.register<Exec>("dotnetBuild") {
    group = "build"
    description = "Builds the .NET console (released Marten 10 from nuget.org). Skipped where there is no .NET SDK."
    workingDir = dotnetProject.asFile
    commandLine("dotnet", "build", "-c", "Release", "-nologo", "-v", "q")
    inputs.files(fileTree(dotnetDir) { include("**/*.cs", "**/*.csproj", "nuget.config") })
    outputs.file(dotnetDll)
    onlyIf("a .NET SDK $minimumSdkMajor or later is installed") {
        dotnetUsable().also { usable -> if (!usable) logger.warn(skipMessage.format(whyNoDotnet())) }
    }
}

tasks.test {
    useJUnitPlatform()
    dependsOn(dotnetBuild)
    onlyIf("a .NET SDK $minimumSdkMajor or later is installed") { dotnetUsable() }
    val lanes = rootProject.extra["suiteLanes"] as Int // -PtestLanes (#25): test JVMs side by side, a database each
    maxParallelForks = lanes
    systemProperty("spike.lanes", lanes)
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStandardStreams = false }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    systemProperty("interop.dotnet.dll", dotnetDll.asFile.absolutePath)
    systemProperty("interop.work.dir", layout.buildDirectory.dir("interop").get().asFile.absolutePath)
    // The console's build is an input: a new Marten pin or a new shape re-runs the checks.
    inputs.files(fileTree(dotnetDir) { include("**/*.cs", "**/*.csproj", "nuget.config") })
    // The checks read a live database: never up to date.
    outputs.upToDateWhen { false }
    workingDir = rootProject.projectDir // build/spike-results stays at the root
}
