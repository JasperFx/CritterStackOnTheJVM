package net.jasperfx.spikes.daemon

import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assumptions.assumeTrue
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.util.concurrent.TimeUnit

/** A process of `spikes/dotnet/DaemonBaseline`: Marten 10.7.0's own daemon, told what to do a line at a time. */
class DotnetDaemon(schema: String, port: Int = Db.directPort, vararg options: String) : AutoCloseable {
    private val log = File(directory, "$schema-$port.log")
    private val process = ProcessBuilder(
        listOf("dotnet", dll.path, "--port", "$port", "--database", Db.database, "--schema", schema, "--timing", "test") + options,
    ).redirectError(log).start()
    private val input = process.outputStream.bufferedWriter()
    private val output = process.inputStream.bufferedReader()

    fun ask(command: String): JsonNode {
        input.write(command)
        input.newLine()
        input.flush()
        val answer = output.readLine() ?: throw AssertionError("the console ended:\n${log.readText()}")
        return json.readTree(answer).also { check(!it.has("error")) { "$command: $answer" } }
    }

    val position: Long get() = ask("status")["position"].asLong()

    /** The agent's status as .NET names it, or null when it has none. */
    val agent: String? get() = ask("status")["agent"].let { if (it.isNull) null else it.asString() }

    /** What it logged: warnings and errors. */
    fun logged(): String = log.readText()

    /** As a process that dies. */
    fun kill() { process.destroyForcibly().waitFor() }

    override fun close() {
        if (process.isAlive) runCatching { ask("stop"); input.write("quit\n"); input.flush() }
        if (!process.waitFor(20, TimeUnit.SECONDS)) kill()
    }

    companion object {
        private val json = JsonMapper.builder().build()
        private val project = File("spikes/dotnet/DaemonBaseline")
        private val dll = File(project, "bin/Release/net10.0/DaemonBaseline.dll").absoluteFile
        val directory: File = File("build/spike-results/daemon").also { it.mkdirs() }

        private val built: Boolean by lazy {
            val sdk = runCatching { ProcessBuilder("dotnet", "--version").start().waitFor() == 0 }.getOrDefault(false)
            if (sdk) {
                val out = File(directory, "dotnet-build.log")
                val code = ProcessBuilder("dotnet", "build", "-c", "Release", "-nologo", "-v", "q").directory(project)
                    .redirectErrorStream(true).redirectOutput(out).start().waitFor()
                check(code == 0) { "the .NET console did not build:\n${out.readText()}" }
            }
            sdk
        }

        /** Builds the console once; the calling test is skipped where there is no .NET SDK. */
        fun assumeAvailable() = assumeTrue(built, "no .NET SDK on the PATH")
    }
}
