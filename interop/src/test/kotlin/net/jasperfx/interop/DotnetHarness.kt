package net.jasperfx.interop

import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Lanes
import org.junit.jupiter.api.Assumptions
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the .NET console (interop/dotnet/MartenInterop: released Marten 10 from nuget.org) against the database the
 * JVM tests use. One process per command; the answer is a JSON document the console writes to a file.
 *
 * Gradle builds the console and passes its path in `interop.dotnet.dll`; where there is no .NET SDK the test task is
 * skipped. Run from an IDE without that property, every test is skipped by [assumeAvailable] with the same message.
 */
object DotnetHarness {
    private val dll: File? = System.getProperty("interop.dotnet.dll")?.let(::File)?.takeIf { it.isFile }
    private val workDir = Lanes.directory(File(System.getProperty("interop.work.dir") ?: "build/interop")).apply { mkdirs() }
    private val calls = AtomicInteger()

    /** Trees only: no class is bound. A JSON number with a fraction keeps its digits (`12.50` stays 12.50). */
    val json: JsonMapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()

    /** The Marten version the console was built on, as it reports it. */
    val martenVersion: String by lazy { run("shapes")["martenVersion"].asString().substringBefore('+') }

    fun assumeAvailable() {
        Assumptions.assumeTrue(
            dll != null,
            "interop harness SKIPPED: the .NET console is not built (interop.dotnet.dll is not set or the file is missing). " +
                "Run it through Gradle (./gradlew interopTest) with a .NET SDK 10 or later installed; see interop/README.md.",
        )
    }

    /** Run one command to its end and read its answer. A non-zero exit fails the test with the console's output. */
    fun run(command: String, shape: String? = null, schema: String? = null, input: String? = null): JsonNode =
        start(command, shape, schema, input).get(120, TimeUnit.SECONDS)

    /** One command of a [batch]: its shape, schema and input as [run] takes them. */
    class Call(val command: String, val shape: String? = null, val schema: String? = null, val input: String? = null)

    /**
     * Several commands in one process, in order, and each one's answer: for checks over many store configurations,
     * which would otherwise start the .NET runtime once per configuration. A command that cannot run fails them all.
     */
    fun batch(calls: List<Call>): List<JsonNode> {
        val request = json.createObjectNode()
        val list = request.putArray("calls")
        for (call in calls) {
            val node = list.addObject().put("command", call.command)
            if (call.shape != null) node.put("shape", call.shape)
            if (call.schema != null) node.put("schema", call.schema)
            if (call.input != null) node.set("input", json.readTree(call.input))
        }
        val answers = start("batch", input = json.writeValueAsString(request)).get(600, TimeUnit.SECONDS)["answers"].items()
        check(answers.size == calls.size) { "the batch answered ${answers.size} of ${calls.size} calls" }
        return answers
    }

    /** Start one command and return at once: for a console that appends while the JVM does. */
    fun start(command: String, shape: String? = null, schema: String? = null, input: String? = null): CompletableFuture<JsonNode> {
        val console = checkNotNull(dll) { "call assumeAvailable() first" }
        val n = calls.incrementAndGet()
        val out = File(workDir, "$n-$command.out.json").also { it.delete() }
        val args = arrayListOf("dotnet", console.absolutePath, command,
            "--host", "localhost", "--port", Db.directPort.toString(), "--database", Db.database, "--out", out.absolutePath)
        if (shape != null) { args += "--shape"; args += shape }
        if (schema != null) { args += "--schema"; args += schema }
        if (input != null) {
            val file = File(workDir, "$n-$command.in.json").also { it.writeText(input) }
            args += "--in"; args += file.absolutePath
        }
        val log = File(workDir, "$n-$command.log")
        val process = ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log).start()
        return process.onExit().thenApply { p ->
            check(p.exitValue() == 0) { "dotnet MartenInterop $command exited ${p.exitValue()}:\n${log.readText()}" }
            json.readTree(out.readText())
        }
    }
}

/** A JSON array's elements as a list (Jackson 3's own `JsonNode.map` maps the node itself, not its elements). */
fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }
