package critterstack.projections.ksp

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile

/**
 * Generates an evolver for every single-stream projection and self-aggregating type with conventional methods
 * (create / apply / shouldDelete) in the module, Kotlin or Java sources alike. Declarations only: nothing reads a
 * method body, and nothing runs at application startup but one `Class.forName` per type.
 */
class ConventionalProjectionProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {

    private val done = HashSet<String>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val analyzer = Analyzer(resolver, logger)
        val emitter = Emitter(logger)
        for (file in resolver.getNewFiles()) {
            for (decl in allClasses(file)) {
                val qn = decl.qualifiedName?.asString() ?: continue
                if (!done.add(qn)) continue
                val candidate = try { analyzer.analyze(decl) } catch (e: Exception) {
                    logger.exception(e); null
                } ?: continue
                val source = emitter.emit(candidate) ?: continue
                val deps = listOfNotNull(file, candidate.aggregate.containingFile).distinct().toTypedArray()
                codeGenerator.createNewFile(
                    Dependencies(aggregating = false, *deps),
                    decl.packageName.asString(),
                    emitter.generatedSimpleName(decl),
                ).use { it.write(source.toByteArray()) }
            }
        }
        return emptyList()
    }

    private fun allClasses(file: KSFile): Sequence<KSClassDeclaration> =
        file.declarations.filterIsInstance<KSClassDeclaration>().flatMap { nested(it) }

    private fun nested(c: KSClassDeclaration): Sequence<KSClassDeclaration> =
        sequenceOf(c) + c.declarations.filterIsInstance<KSClassDeclaration>().filter { !it.isCompanionObject }.flatMap { nested(it) }
}

class ConventionalProjectionProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        ConventionalProjectionProcessor(environment.codeGenerator, environment.logger)
}
