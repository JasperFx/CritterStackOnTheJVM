package critterstack.projections.ksp

import critterstack.events.EventEnvelope

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.kspLoggingLevels
import com.tschuchort.compiletesting.kspWithCompilation
import com.tschuchort.compiletesting.symbolProcessorProviders
import com.tschuchort.compiletesting.useKsp2
import com.tschuchort.compiletesting.kspSourcesDir
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import java.io.File

/** Compiles snippets with the processor in-process (GeneratorHarness's role). */
@OptIn(ExperimentalCompilerApi::class)
object Harness {
    class Result(val compilation: KotlinCompilation, val result: JvmCompilationResult) {
        val ok get() = result.exitCode == KotlinCompilation.ExitCode.OK
        val messages: String get() = result.messages
        val diagnostics: List<String> get() = messages.lines().filter { Regex("(JFXEVT|CSJVM)\\d+").containsMatchIn(it) }
        fun ids(): List<String> = diagnostics.mapNotNull { Regex("(JFXEVT|CSJVM)\\d+").find(it)?.value }
        val generated: Map<String, String> get() = compilation.kspSourcesDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.name to it.readText() }
        fun loadClass(name: String): Class<*> = result.classLoader.loadClass(name)
        /** Calls `fun scenario(): String` in the snippet's file (package t). */
        fun scenario(file: String = "SubjectKt"): String = loadClass("t.$file").getMethod("scenario").invoke(null) as String
        fun warnings(id: String) = diagnostics.filter { it.startsWith("w:") && id in it }
        fun errors(id: String) = diagnostics.filter { it.startsWith("e:") && id in it }
        fun generatedFor(simple: String): String? = generated["${simple}Evolver.kt"]
    }

    /** Run helpers compiled with every snippet (package t). */
    private val SUPPORT = SourceFile.kotlin("Support.kt", """
        package t
        import critterstack.projections.*
        import critterstack.events.*
        import java.util.UUID
        val ID: UUID = UUID(0, 1)
        fun <S> fold(ev: Evolver<S>, vararg events: Any): S? {
            var s: S? = null
            events.forEachIndexed { i, e -> s = ev.evolve(s, ID, EventEnvelope.of(e, i + 1L, i + 1L, ID)) }
            return s
        }
        fun <S> foldAsync(ev: SuspendEvolver<S>, session: ProjectionSession?, vararg events: Any): S? = kotlinx.coroutines.runBlocking {
            var s: S? = null
            events.forEachIndexed { i, e -> s = ev.evolve(s, ID, session, EventEnvelope.of(e, i + 1L, i + 1L, ID)) }
            s
        }
        fun handled(ev: Evolver<*>) = ev.handledEventTypes().map { it.simpleName }.sorted().joinToString(",")
        fun handledAsync(ev: SuspendEvolver<*>) = ev.handledEventTypes().map { it.simpleName }.sorted().joinToString(",")
    """.trimIndent())

    fun run(vararg sources: SourceFile, warningsAsErrors: Boolean = false): Result {
        val c = KotlinCompilation().apply {
            this.sources = sources.toList() + SUPPORT
            allWarningsAsErrors = warningsAsErrors
            inheritClassPath = true
            messageOutputStream = java.io.OutputStream.nullOutputStream()
            jvmTarget = "21"
            useKsp2()
            symbolProcessorProviders = mutableListOf(ConventionalProjectionProcessorProvider())
            kspWithCompilation = true
            kspLoggingLevels = setOf(org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity.ERROR, org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity.WARNING, org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity.INFO, org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity.LOGGING)
        }
        return Result(c, c.compile())
    }

    fun kotlin(src: String, name: String = "Subject.kt") = SourceFile.kotlin(name, src)
    fun java(name: String, src: String) = SourceFile.java(name, src)
}
