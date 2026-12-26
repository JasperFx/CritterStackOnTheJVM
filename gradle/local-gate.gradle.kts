// `./gradlew localGate` (issue #25): the one entry point for what every push runs. Applied by the root build.
//
// The steps are the commands a push was checked with by hand, in this order, each a Gradle build of its own, so that
// one that breaks (a failed compile included) cannot keep the next from running:
//
//   1. sqlInjectionGate
//   2. databaseLayerTest -PskipDisruptive                                  PostgreSQL latest
//   3. modulesTest       -PskipDisruptive -PtestLanes=<n>                  PostgreSQL latest
//   4. databaseLayerTest -PskipDisruptive -Dspike.pg=15                    PostgreSQL 15
//   5. modulesTest       -PskipDisruptive -PtestLanes=<n> -Dspike.pg=15    PostgreSQL 15
//
// The lanes are one per processor and at most 4, where the measurements on #25 stopped gaining; `localGate
// -PtestLanes=1` runs every suite in one JVM.
//
// Every step runs whatever the ones before it did, the output ends with one line per step, and the task fails when any
// step failed. The disruptive tests are never part of it. What it writes, under build/local-gate/:
//
//   report.md                 the steps, each suite's counts and duration beside the last run's, the slowest classes
//   durations.csv             one line per step and per suite for every run of the gate, oldest first
//   <step>/output.log         the step's own output
//   <step>/test-cases.txt     every test case that ran, sorted: suite, class, name and outcome, tab separated
//   <step>/passed-cases.txt   the same list of the last run of the step that passed
//   <step>/missing-cases.txt  the cases of that list this run did not have, when there are any
import org.w3c.dom.Element
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import javax.xml.parsers.DocumentBuilderFactory

/** One Gradle build of the gate. [suites] are the project directories whose tests it runs. */
class GateStep(val id: String, val title: String, val arguments: List<String>, val suites: List<File>) : java.io.Serializable

/** One `testcase` of a JUnit XML report. */
class GateCase(val suite: String, val className: String, val name: String, val outcome: String, val seconds: Double) {
    // Without what differs from one JVM to the next: a parameterized case may be named after an object with no toString().
    val key get() = listOf(suite, className, name).joinToString("\t") {
        it.replace(Regex("(?<=Lambda/)0x[0-9a-f]+"), "").replace(Regex("@[0-9a-f]{1,8}\\b"), "@").replace(Regex("[\\t\\r\\n]+"), " ")
    }
}

/** One suite's result in one step. [repeated] is false when Gradle kept the result of an earlier step of this gate. */
class GateSuite(val name: String, val cases: List<GateCase>, val seconds: Double, val repeated: Boolean) {
    fun count(outcome: String) = cases.count { it.outcome == outcome }
}

class GateResult(val step: GateStep, val exitCode: Int, val seconds: Long, val suites: List<GateSuite>, val problems: List<String>, val notes: List<String>) {
    val passed get() = exitCode == 0 && problems.isEmpty()
    val cases get() = suites.flatMap { it.cases }
}

/** Everything written goes to the step's log and to the gate's own output. */
class TeeOutputStream(private val log: OutputStream, private val console: OutputStream) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    @Synchronized override fun write(b: ByteArray, off: Int, len: Int) { log.write(b, off, len); console.write(b, off, len) }
    override fun flush() { log.flush(); console.flush() }
}

abstract class LocalGate : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations
    @get:Inject abstract val cancelled: org.gradle.initialization.BuildCancellationToken
    @get:Internal lateinit var steps: List<GateStep>
    @get:Internal lateinit var root: File
    @get:Internal lateinit var output: File
    @get:Internal var lanes = 1
    /** Name and port of each database the steps need. */
    @get:Internal lateinit var databases: Map<String, Int>

    private fun results(suite: File) = File(suite, "build/test-results/test").listFiles { f -> f.name.endsWith(".xml") }.orEmpty().sorted()

    private fun duration(seconds: Long) = if (seconds < 60) "${seconds}s" else "${seconds / 60}m ${seconds % 60}s"

    @TaskAction
    fun run() {
        for ((name, port) in databases) {
            runCatching { Socket().use { it.connect(InetSocketAddress("localhost", port), 2_000) } }.onFailure {
                throw GradleException("localGate ran nothing: $name does not answer on port $port. Start the databases with: docker compose up -d --wait")
            }
        }
        val started = Instant.now()
        // A result left by an earlier run must never be counted, and with none on disk Gradle runs every test task again.
        steps.flatMap { it.suites }.distinct().forEach { suite -> results(suite).forEach { it.delete() } }

        val history = File(output, "durations.csv")
        val previous = if (history.isFile) history.readLines().drop(1).map { it.split(",") }.filter { it.size == 9 }.associate { (it[2] to it[3]) to it[7].toLong() } else emptyMap()
        val commit = commit()

        val done = steps.map { step ->
            logger.lifecycle("\nlocalGate: ${step.title}: ./gradlew ${step.arguments.joinToString(" ")}")
            val begin = Instant.now()
            // Whatever goes wrong here, an unreadable report included, is this step's failure and never the end of the gate.
            runCatching { runStep(step) }.getOrElse { e ->
                if (cancelled.isCancellationRequested) throw e
                GateResult(step, -1, ChronoUnit.SECONDS.between(begin, Instant.now()), emptyList(), listOf("the gate could not finish the step: $e"), emptyList())
            }.also { record(history, started, commit, it) }
        }

        File(output, "report.md").writeText(report(done, commit, previous))
        val width = done.maxOf { it.step.title.length }
        logger.lifecycle("\nlocalGate on $commit: ${duration(ChronoUnit.SECONDS.between(started, Instant.now()))}. Report: ${File(output, "report.md").relativeTo(root)}")
        for (r in done) for (line in r.problems + r.notes) logger.lifecycle("  ${r.step.title}: $line")
        val lines = done.joinToString("\n") { line(it, width, previous) }
        // Gradle prints a failure last, so the lines go into its message: they end the output either way.
        if (done.any { !it.passed }) throw GradleException("localGate FAILED\n$lines")
        logger.lifecycle(lines)
    }

    private fun line(r: GateResult, width: Int, previous: Map<Pair<String, String>, Long>): String {
        val counts = if (r.step.suites.isEmpty()) "" else "${r.cases.size} tests, ${r.cases.count { it.outcome == "failed" }} failed, ${r.cases.count { it.outcome == "skipped" }} skipped, "
        val before = previous[r.step.id to "total"]?.let { " (last run ${duration(it)})" }.orEmpty()
        return "  ${if (r.passed) "PASSED" else "FAILED"}  ${r.step.title.padEnd(width)}  $counts${duration(r.seconds)}$before"
    }

    private fun runStep(step: GateStep): GateResult {
        val dir = File(output, step.id).apply { mkdirs() }
        val begin = Instant.now()
        val wrapper = if (System.getProperty("os.name").startsWith("Windows")) listOf("cmd", "/c", "gradlew.bat") else listOf("./gradlew")
        // Through Gradle's own exec, so that a cancelled gate takes the step it is in with it.
        val exitCode = File(dir, "output.log").outputStream().use { log ->
            val both = TeeOutputStream(log, System.out)
            exec.exec {
                commandLine(wrapper + step.arguments + listOf("--continue", "--no-build-cache", "--console=plain"))
                workingDir = root
                standardOutput = both
                errorOutput = both
                isIgnoreExitValue = true
            }.exitValue
        }
        val seconds = ChronoUnit.SECONDS.between(begin, Instant.now())

        val problems = ArrayList<String>()
        val notes = ArrayList<String>()
        if (exitCode != 0) problems += "Gradle exited with $exitCode (${File(dir, "output.log").relativeTo(root)})"
        val suites = step.suites.mapNotNull { suite ->
            val files = results(suite)
            if (files.isEmpty()) {
                // The one suite that may be left out: the interop harness where there is no .NET SDK (interop/README.md).
                if (File(dir, "output.log").readText().contains("${suite.name} harness SKIPPED")) notes += "${suite.name} DID NOT RUN: no usable .NET SDK"
                else problems += "${suite.name} has tests and reported none"
                null
            } else read(suite, files, begin)
        }
        suites.filter { !it.repeated }.takeIf { it.isNotEmpty() }?.let { kept ->
            notes += "${kept.sumOf { it.cases.size }} of the tests are the earlier step's: nothing they depend on differs here (${kept.joinToString { it.name }})"
        }
        val now = suites.flatMap { it.cases }
        val failed = now.filter { it.outcome == "failed" }
        for (case in failed.take(20)) notes += "failed: ${case.suite} ${case.className}.${case.name}"
        if (failed.size > 20) notes += "failed: ${failed.size - 20} more, in ${File(dir, "test-cases.txt").relativeTo(root)}"

        // By name, against the last run of the step that passed: a suite that quietly runs fewer tests is said out loud.
        val list = File(dir, "test-cases.txt")
        val good = File(dir, "passed-cases.txt")
        val missing = File(dir, "missing-cases.txt").also { it.delete() }
        if (good.isFile) {
            val names = now.groupingBy { it.key }.eachCount()
            val gone = good.readLines().map { it.substringBeforeLast('\t') }.groupingBy { it }.eachCount().filter { (key, count) -> (names[key] ?: 0) < count }
            if (gone.isNotEmpty()) {
                missing.writeText(gone.keys.joinToString("\n", postfix = "\n"))
                notes += "test cases of the last passed run that did not run: ${gone.size} (${missing.relativeTo(root)})"
            }
        }
        if (step.suites.isNotEmpty()) {
            list.writeText(now.map { "${it.key}\t${it.outcome}" }.sorted().joinToString("\n", postfix = "\n"))
            if (exitCode == 0 && problems.isEmpty()) list.copyTo(good, overwrite = true)
        }
        return GateResult(step, exitCode, seconds, suites, problems, notes)
    }

    /** A suite's JUnit XML. Its duration is the time from its first class to its last, so test JVMs side by side count once. */
    private fun read(suite: File, files: List<File>, begin: Instant): GateSuite {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val cases = ArrayList<GateCase>()
        var first = Double.MAX_VALUE
        var last = 0.0
        for (file in files) {
            val root = builder.parse(file).documentElement
            val from = OffsetDateTime.parse(root.getAttribute("timestamp").let { if (it.endsWith("Z")) it else it + "Z" }).toInstant().toEpochMilli() / 1000.0
            first = minOf(first, from)
            last = maxOf(last, from + root.getAttribute("time").toDouble())
            val nodes = root.getElementsByTagName("testcase")
            for (i in 0 until nodes.length) {
                val node = nodes.item(i) as Element
                val outcome = when {
                    node.getElementsByTagName("failure").length + node.getElementsByTagName("error").length > 0 -> "failed"
                    node.getElementsByTagName("skipped").length > 0 -> "skipped"
                    else -> "passed"
                }
                cases += GateCase(suite.name, node.getAttribute("classname"), node.getAttribute("name"), outcome, node.getAttribute("time").toDouble())
            }
        }
        return GateSuite(suite.name, cases, last - first, files.any { it.lastModified() >= begin.toEpochMilli() })
    }

    private fun record(history: File, started: Instant, commit: String, r: GateResult) {
        if (!history.isFile) history.writeText("started,commit,step,suite,tests,failed,skipped,seconds,result\n")
        fun row(suite: String, cases: List<GateCase>, seconds: Long, passed: Boolean) = history.appendText(
            listOf(started.truncatedTo(ChronoUnit.SECONDS), commit, r.step.id, suite, cases.size, cases.count { it.outcome == "failed" },
                cases.count { it.outcome == "skipped" }, seconds, if (passed) "passed" else "failed").joinToString(",", postfix = "\n"))
        for (s in r.suites.filter { it.repeated }) row(s.name, s.cases, s.seconds.toLong(), s.count("failed") == 0)
        row("total", r.cases, r.seconds, r.passed)
    }

    private fun report(done: List<GateResult>, commit: String, previous: Map<Pair<String, String>, Long>) = buildString {
        fun last(step: String, suite: String) = previous[step to suite]?.let(::duration) ?: "-"
        appendLine("# localGate on $commit: ${if (done.all { it.passed }) "passed" else "FAILED"}\n")
        appendLine("${Runtime.getRuntime().availableProcessors()} processors, $lanes test ${if (lanes == 1) "lane" else "lanes"}, JDK ${System.getProperty("java.version")}, ${System.getProperty("os.name")}.\n")
        appendLine("| Step | Result | Tests | Failed | Skipped | Duration | Last run |\n|---|---|---:|---:|---:|---:|---:|")
        for (r in done) {
            val counts = if (r.step.suites.isEmpty()) "| | " else "${r.cases.size} | ${r.cases.count { it.outcome == "failed" }} | ${r.cases.count { it.outcome == "skipped" }}"
            appendLine("| ${r.step.title} | ${if (r.passed) "passed" else "FAILED"} | $counts | ${duration(r.seconds)} | ${last(r.step.id, "total")} |")
        }
        for (r in done.filter { it.step.suites.isNotEmpty() }) {
            appendLine("\n## ${r.step.title}\n\n`./gradlew ${r.step.arguments.joinToString(" ")}`\n")
            for (line in r.problems + r.notes) appendLine("- $line")
            appendLine("\n| Suite | Tests | Failed | Skipped | Duration | Last run |\n|---|---:|---:|---:|---:|---:|")
            for (s in r.suites) appendLine("| `${s.name}` | ${s.cases.size} | ${s.count("failed")} | ${s.count("skipped")} | ${if (s.repeated) duration(s.seconds.toLong()) else "earlier step"} | ${last(r.step.id, s.name)} |")
            appendLine("\n| Slowest classes | Tests | Time |\n|---|---:|---:|")
            r.suites.filter { it.repeated }.flatMap { it.cases }.groupBy { it.suite to it.className }.entries.sortedByDescending { (_, cases) -> cases.sumOf { it.seconds } }.take(10)
                .forEach { (c, cases) -> appendLine("| `${c.first}` ${c.second} | ${cases.size} | ${duration(cases.sumOf { it.seconds }.toLong())} |") }
        }
    }

    /** The checked commit, with a `+` when the tree has changes that are not in it. */
    private fun commit(): String = runCatching {
        fun git(vararg arguments: String) = ProcessBuilder(listOf("git") + arguments).directory(root).start().inputStream.bufferedReader().readText().trim()
        git("rev-parse", "--short", "HEAD") + if (git("status", "--porcelain").isEmpty()) "" else "+"
    }.getOrDefault("unknown")
}

@Suppress("UNCHECKED_CAST") val databaseLayerProjects = extra["databaseLayerProjects"] as List<String>
fun suitesOf(paths: List<String>) = paths.map { project(it).projectDir }.filter { File(it, "src/test").isDirectory }.sorted()

tasks.register<LocalGate>("localGate") {
    group = "verification"
    description = "Everything a push is checked with: the SQL gate, the database layer and the modules, then both test runs on PostgreSQL 15 (#25)."
    val databaseLayer = suitesOf(databaseLayerProjects)
    val modules = suitesOf(subprojects.map { it.path }.filter { it !in databaseLayerProjects })
    root = rootDir
    output = layout.buildDirectory.dir("local-gate").get().asFile
    databases = mapOf("PostgreSQL latest" to 15432, "PostgreSQL 15" to 15433)
    lanes = providers.gradleProperty("testLanes").orNull?.toInt() ?: minOf(4, Runtime.getRuntime().availableProcessors())
    val tests = listOf("-PskipDisruptive")
    val inLanes = listOf("-PtestLanes=$lanes")
    val on15 = listOf("-Dspike.pg=15")
    steps = listOf(
        GateStep("sql-injection-gate", "SQL injection gate", listOf("sqlInjectionGate"), emptyList()),
        GateStep("database-layer-latest", "Database layer, PostgreSQL latest", listOf("databaseLayerTest") + tests, databaseLayer),
        GateStep("modules-latest", "Modules, PostgreSQL latest", listOf("modulesTest") + tests + inLanes, modules),
        GateStep("database-layer-15", "Database layer, PostgreSQL 15", listOf("databaseLayerTest") + tests + on15, databaseLayer),
        GateStep("modules-15", "Modules, PostgreSQL 15", listOf("modulesTest") + tests + inLanes + on15, modules),
    )
}
