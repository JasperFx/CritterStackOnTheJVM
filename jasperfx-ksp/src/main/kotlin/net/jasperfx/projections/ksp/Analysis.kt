package net.jasperfx.projections.ksp


import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.getConstructors
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.isAbstract
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.isProtected
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.FunctionKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin

/**
 * The declaration half of JasperFx.Events.SourceGenerator's AggregateAnalyzer, on KSP. KSP sees declarations, never
 * method bodies or call sites, so the three things the .NET generator reads from bodies are declared instead:
 * an explicit `evolve`'s event set ([Names.HANDLES] or a sealed parameter type), unconditional deletes
 * ([Names.DELETE_ON]) and "this type is an aggregate" ([Names.AGGREGATE]).
 */
internal object Names {
    const val PKG = "net.jasperfx.projections"
    const val ENVELOPE = "net.jasperfx.events.EventEnvelope"
    const val SESSION = "$PKG.ProjectionSession"
    const val PROJECTION_BASE = "$PKG.SingleStreamProjection"
    const val AGGREGATE = "$PKG.Aggregate"
    const val HANDLES = "$PKG.Handles"
    const val DELETE_ON = "$PKG.DeleteOn"
    const val IDENTITY = "$PKG.Identity"
    const val IGNORE = "$PKG.Ignore"
    const val COMPLETION_STAGE = "java.util.concurrent.CompletionStage"
    const val COMPLETABLE_FUTURE = "java.util.concurrent.CompletableFuture"
    val HANDLER_NAMES = setOf("apply", "create", "shouldDelete")
}

/** Diagnostic ids reuse JasperFx's where the rule is the same, so the .NET docs still explain them. */
internal object Diag {
    const val NOTHING_TO_FOLD = "JFXEVT007"
    const val UNNAMEABLE = "JFXEVT008"
    const val NON_PUBLIC = "JFXEVT009"
    const val VALUE_TYPE = "JFXEVT020"
    /** JVM-only: a public handler-named method with a shape the processor cannot call (.NET silently drops it). */
    const val BAD_SIGNATURE = "CSJVM001"
    /** JVM-only: an event needs a new aggregate but there is no create, event constructor or no-arg constructor. */
    const val CANNOT_CONSTRUCT = "CSJVM002"
    /** JVM-only: an explicit `evolve` whose event set the store cannot know (catch-all is allowed, but said). */
    const val CATCH_ALL = "CSJVM003"
}

internal enum class Kind { APPLY, CREATE, SHOULD_DELETE }
internal enum class Param { AGGREGATE, WRAPPER, ENVELOPE, SESSION, DATA }
internal enum class Owner { AGGREGATE_INSTANCE, AGGREGATE_STATIC, PROJECTION_INSTANCE, PROJECTION_STATIC, CONSTRUCTOR }

internal class Handler(
    val kind: Kind,
    val owner: Owner,
    val name: String,
    /** Fully-qualified event type, as written in Kotlin (`a.b.Outer.Inner`). */
    val eventType: String,
    val eventDecl: KSClassDeclaration,
    val params: List<Param>,
    val isSuspend: Boolean,
    val returnsStage: Boolean,
    val returnsUnit: Boolean,
    /** True when declared on a base class of the type it was found on (explicit-evolve routing, #1241). */
    val inherited: Boolean,
    val node: KSNode,
) {
    val async get() = isSuspend || returnsStage || Param.SESSION in params
}

internal class Candidate(
    /** The class the evolver is generated for: the projection, or the self-aggregating type. */
    val type: KSClassDeclaration,
    val aggregate: KSClassDeclaration,
    /** The aggregate as Kotlin source, with type arguments for a projection over a closed generic (`Doc<Int>`). */
    val aggregateName: String,
    val isProjection: Boolean,
    val handlers: List<Handler>,
    val deleteOn: List<KSClassDeclaration>,
    /** Self-aggregating type with its own public evolve: (function, its declared event set or null = catch-all). */
    val explicitEvolve: KSFunctionDeclaration?,
    val explicitEvolveTypes: List<KSClassDeclaration>?,
    val construction: Construction,
) {
    val async get() = handlers.any { it.async } || (explicitEvolve?.modifiers?.contains(Modifier.SUSPEND) == true)
}

internal sealed interface Construction {
    /** `Agg()`: a public (or same-module) no-arg constructor, or a Kotlin constructor whose parameters all have defaults. */
    object Direct : Construction
    /** A private/protected no-arg constructor: a cached reflective constructor in the generated file (UnsafeAccessor's JVM form). */
    object Reflective : Construction
    /** No way to build one: any Apply-only event is a build error (CSJVM002). */
    object None : Construction
}

internal class Analyzer(private val resolver: Resolver, private val logger: KSPLogger) {

    private val envelope = resolver.getClassDeclarationByName(resolver.getKSNameFromString(Names.ENVELOPE))
    private val session = resolver.getClassDeclarationByName(resolver.getKSNameFromString(Names.SESSION))

    /** Non-public handlers already reported, so a method is reported once (#15). */
    private val reportedNonPublic = HashSet<String>()

    /** Non-public handler-shaped members found by the current analysis, reported only if something names the type. */
    private val pendingNonPublic = ArrayList<Triple<String, KSNode, String>>()

    private fun reportPending(report: Boolean) {
        if (report) for ((display, node, remedy) in pendingNonPublic)
            if (reportedNonPublic.add(display))
                logger.warn("${Diag.NON_PUBLIC}: '$display' looks like a projection handler but is not public, so it will not be called. $remedy", node)
        pendingNonPublic.clear()
    }

    /** Aggregates a projection in this compilation covers: no self-aggregating evolver for them (#2). */
    val coveredByProjection = HashSet<String>()

    /** The aggregate a projection subclass is over, if [decl] is one. */
    fun projectionAggregate(decl: KSClassDeclaration): String? {
        if (decl.classKind != ClassKind.CLASS || decl.isAbstract()) return null
        val base = projectionBase(decl) ?: return null
        // A projection with its own evolve generates nothing, so it covers nothing (the aggregate keeps its evolver).
        if (overridesEvolve(decl)) return null
        return base.arguments.firstOrNull()?.type?.resolve()?.declaration?.qualifiedName?.asString()
    }

    private fun overridesEvolve(decl: KSClassDeclaration) =
        decl.getDeclaredFunctions().any { it.simpleName.asString() in setOf("evolve", "evolveAsync") && Modifier.OVERRIDE in it.modifiers }

    fun analyze(decl: KSClassDeclaration): Candidate? {
        if (decl.classKind != ClassKind.CLASS || decl.isAbstract()) return null
        val base = projectionBase(decl)
        if (base != null) return analyzeProjection(decl, base)
        // partial_projection_for_required_member_aggregate_suppresses_snapshot_fallback
        if (decl.qualifiedName?.asString() in coveredByProjection && !hasAnnotation(decl, Names.AGGREGATE)) return null
        return analyzeSelfAggregating(decl)
    }

    // ---- projection subclasses ----

    private fun projectionBase(decl: KSClassDeclaration): KSType? =
        decl.getAllSuperTypes().firstOrNull { it.declaration.qualifiedName?.asString() == Names.PROJECTION_BASE }

    private fun analyzeProjection(decl: KSClassDeclaration, base: KSType): Candidate? {
        // OwnDispatchOverrideTests: overriding evolve / evolveAsync opts out completely, with no diagnostic.
        if (overridesEvolve(decl)) return null
        val aggType = base.arguments.firstOrNull()?.type?.resolve() ?: return null
        val agg = aggType.declaration as? KSClassDeclaration ?: return null
        if (isValueClass(agg)) {
            logger.error("${Diag.VALUE_TYPE}: Aggregate type '${agg.simpleName.asString()}' is a value class; event-sourced aggregates must be reference types (class, data class or record).", decl)
            return null
        }
        val handlers = ArrayList<Handler>()
        handlers += discover(agg, aggregate = agg, onAggregate = true, ownMethodsOnly = false)
        handlers += discover(decl, aggregate = agg, onAggregate = false, ownMethodsOnly = false)
        handlers += eventConstructors(agg)
        val deleteOn = classArgs(decl, Names.DELETE_ON)
        reportPending(true) // a projection names its handlers (a_projection_whose_only_handlers_are_non_public_is_reported)
        if (handlers.isEmpty() && deleteOn.isEmpty()) return null
        if (!nameable(decl) || !nameable(agg)) return null
        return Candidate(decl, agg, render(aggType), true, dedupe(handlers), deleteOn, null, null, construction(agg))
    }

    // ---- self-aggregating types ----

    private fun analyzeSelfAggregating(decl: KSClassDeclaration): Candidate? {
        val marked = hasAnnotation(decl, Names.AGGREGATE)
        if (decl.typeParameters.isNotEmpty()) {
            val hasHandlers = decl.getDeclaredFunctions().any { it.simpleName.asString() in Names.HANDLER_NAMES || it.simpleName.asString() == "evolve" }
            if (hasHandlers && (hasIdentity(decl) || marked))
                logger.warn("${Diag.UNNAMEABLE}: No evolver is generated from '${decl.simpleName.asString()}' because it is an open generic type, so a generated file cannot name one closed form; register a projection over the closed form (SingleStreamProjection<${decl.simpleName.asString()}<X>, ...>).", decl)
            return null
        }
        val evolve = decl.getDeclaredFunctions().firstOrNull {
            it.simpleName.asString().let { n -> n == "evolve" || n == "evolveAsync" } && isPublic(it) && !hasAnnotation(it, Names.IGNORE)
        }
        if (evolve == null && !hasIdentity(decl) && !marked) {
            // skips_type_without_id_property / skips_identity_less_aggregate_without_boundary_attribute: silent.
            return null
        }
        if (isValueClass(decl)) {
            val found = discover(decl, decl, true, false)
            reportPending(false)
            if (evolve != null || found.isNotEmpty() || marked)
                logger.error("${Diag.VALUE_TYPE}: Aggregate type '${decl.simpleName.asString()}' is a value class; event-sourced aggregates must be reference types (class, data class or record).", decl)
            return null
        }
        if (evolve != null) {
            if (!hasIdentity(decl) && !marked) return null // skips_identity_less_evolve_aggregate_without_boundary_attribute
            // EvolveWithInheritedConventionalMethodsTests: evolve owns everything the type declares itself; only
            // conventional methods inherited from base classes are collected.
            val inherited = discover(decl, decl, onAggregate = true, ownMethodsOnly = false).filter { it.inherited }
            reportPending(false) // evolve owns the type's own methods (a_self_aggregate_with_an_evolve_method_is_not_reported)
            if (!nameable(decl)) return null
            val types = evolveEventTypes(decl, evolve)
            if (types == null)
                logger.info("${Diag.CATCH_ALL}: '${decl.simpleName.asString()}.evolve' declares no event set (no sealed parameter type, no @Handles), so every event reaches it and the store cannot filter.", evolve)
            return Candidate(decl, decl, qualified(decl), false, dedupe(inherited), classArgs(decl, Names.DELETE_ON), evolve, types, construction(decl))
        }
        val handlers = discover(decl, decl, onAggregate = true, ownMethodsOnly = false) + eventConstructors(decl)
        // Reported only when something names the type: a public handler, or @Aggregate (the Snapshot<T>() stand-in).
        reportPending(handlers.isNotEmpty() || marked)
        if (handlers.isEmpty()) {
            if (marked) logger.error("${Diag.NOTHING_TO_FOLD}: '${decl.simpleName.asString()}' is marked @Aggregate but has no public create, apply, shouldDelete, event constructor or evolve to fold events with.", decl)
            return null
        }
        if (!nameable(decl)) return null
        return Candidate(decl, decl, qualified(decl), false, dedupe(handlers), classArgs(decl, Names.DELETE_ON), null, null, construction(decl))
    }

    // ---- handler discovery (AggregateAnalyzer.DiscoverMethodsOnType / AnalyzeMethod) ----

    /**
     * Walks [type] and its base classes (derived first: a derived method shadows a base one with the same signature).
     * Companion-object functions count as static. Non-public handler-shaped methods are reported once (JFXEVT009).
     */
    private fun discover(type: KSClassDeclaration, aggregate: KSClassDeclaration, onAggregate: Boolean, ownMethodsOnly: Boolean): List<Handler> {
        val out = ArrayList<Handler>()
        val seen = HashSet<String>()
        val publicSignatures = HashSet<String>()
        val chain = ArrayList<Pair<KSClassDeclaration, Boolean>>() // (class, inherited)
        var c: KSClassDeclaration? = type
        var inherited = false
        while (c != null && c.qualifiedName?.asString() != "kotlin.Any" && c.qualifiedName?.asString() != "java.lang.Object") {
            if (c.qualifiedName?.asString() == Names.PROJECTION_BASE) break
            chain += c to inherited
            if (ownMethodsOnly) break
            c = c.superTypes.map { it.resolve().declaration }.filterIsInstance<KSClassDeclaration>().firstOrNull { it.classKind == ClassKind.CLASS }
            inherited = true
        }
        val nonPublic = ArrayList<Pair<KSFunctionDeclaration, Handler>>()
        for ((cls, isInherited) in chain) {
            val fns = cls.getDeclaredFunctions().map { it to false } +
                (cls.declarations.filterIsInstance<KSClassDeclaration>().firstOrNull { it.isCompanionObject }?.getDeclaredFunctions()?.map { it to true } ?: emptySequence())
            for ((fn, inCompanion) in fns) {
                val name = fn.simpleName.asString()
                if (name !in Names.HANDLER_NAMES || fn.functionKind == FunctionKind.ANONYMOUS) continue
                if (hasAnnotation(fn, Names.IGNORE)) continue
                val isStatic = inCompanion || fn.functionKind == FunctionKind.STATIC
                val owner = when {
                    onAggregate && isStatic -> Owner.AGGREGATE_STATIC
                    onAggregate -> Owner.AGGREGATE_INSTANCE
                    isStatic -> Owner.PROJECTION_STATIC
                    else -> Owner.PROJECTION_INSTANCE
                }
                val result = analyzeMethod(fn, aggregate, owner, isInherited)
                val sig = signature(fn)
                if (result == null) continue
                if (!isPublic(fn)) {
                    nonPublic += fn to result
                    continue
                }
                if (!seen.add(sig)) continue // derived wins (inherited_apply_is_shadowed_by_derived_override_with_same_signature)
                publicSignatures += sig
                out += result
            }
        }
        for ((fn, _) in nonPublic) {
            val sig = signature(fn)
            if (sig in publicSignatures) continue
            val owner = (fn.parentDeclaration as? KSClassDeclaration)?.let { if (it.isCompanionObject) it.parentDeclaration else it }?.simpleName?.asString()
            val display = "$owner.${fn.simpleName.asString()}(${fn.parameters.joinToString(", ") { it.type.resolve().declaration.simpleName.asString() }})"
            pendingNonPublic += Triple(display, fn as KSNode, "Make it public, or rename it if it is not a handler.")
        }
        return out
    }

    // The type arguments are part of it: apply(EventEnvelope<V1.Created>) and apply(EventEnvelope<V2.Created>) are two
    // handlers (Marten's Bug_4178), and a derived override of one shadows only that one.
    private fun signature(fn: KSFunctionDeclaration) =
        fn.simpleName.asString() + fn.parameters.joinToString(",", "(", ")") { signatureOf(it.type.resolve()) }

    private fun signatureOf(type: KSType): String {
        val name = type.declaration.qualifiedName?.asString() ?: "?"
        if (type.arguments.isEmpty()) return name
        return name + type.arguments.joinToString(",", "<", ">") { argument -> argument.type?.resolve()?.let(::signatureOf) ?: "*" }
    }

    /** Classifies parameters and return type. Null: not a handler. A public, handler-named, unusable method is an error. */
    private fun analyzeMethod(fn: KSFunctionDeclaration, aggregate: KSClassDeclaration, owner: Owner, inherited: Boolean): Handler? {
        val name = fn.simpleName.asString()
        val kind = when (name) { "apply" -> Kind.APPLY; "create" -> Kind.CREATE; else -> Kind.SHOULD_DELETE }
        if (fn.parameters.isEmpty()) return null // a_non_public_method_that_is_not_a_handler_shape_is_not_reported (Apply())
        val params = ArrayList<Param>()
        var event: KSClassDeclaration? = null
        var eventName: String? = null
        for (p in fn.parameters) {
            val t = p.type.resolve()
            val d = t.declaration as? KSClassDeclaration
            val qn = d?.qualifiedName?.asString()
            when {
                d == aggregate || (qn != null && qn == aggregate.qualifiedName?.asString()) -> params += Param.AGGREGATE
                qn == Names.ENVELOPE -> {
                    val arg = t.arguments.firstOrNull()?.type?.resolve()?.declaration as? KSClassDeclaration
                    if (arg == null || arg.qualifiedName?.asString() in setOf("kotlin.Any", "java.lang.Object")) params += Param.ENVELOPE
                    else if (event == null) { params += Param.WRAPPER; event = arg; eventName = qualified(arg) }
                    else return badShape(fn, "a second event parameter '${p.name?.asString()}'")
                }
                qn == Names.SESSION -> params += Param.SESSION
                event == null && d != null -> { params += Param.DATA; event = d; eventName = qualified(d) }
                else -> return badShape(fn, "an unsupported parameter '${p.name?.asString()}: ${d?.simpleName?.asString() ?: "?"}'")
            }
        }
        if (event == null) return null // only an envelope: no event type
        val ret = fn.returnType?.resolve()
        val retQn = ret?.declaration?.qualifiedName?.asString()
        val isSuspend = Modifier.SUSPEND in fn.modifiers
        val returnsStage = retQn == Names.COMPLETION_STAGE || retQn == Names.COMPLETABLE_FUTURE
        val payload = if (returnsStage) ret?.arguments?.firstOrNull()?.type?.resolve() else ret
        val payloadQn = payload?.declaration?.qualifiedName?.asString()
        val returnsUnit = payloadQn == "kotlin.Unit" || payloadQn == "java.lang.Void" || retQn == null
        if (kind == Kind.SHOULD_DELETE && payloadQn != "kotlin.Boolean" && payloadQn != "java.lang.Boolean")
            return badShape(fn, "a return type '${payload?.declaration?.simpleName?.asString()}': shouldDelete must return Boolean")
        if (kind == Kind.CREATE && (owner == Owner.AGGREGATE_INSTANCE))
            return badShape(fn, "an instance create on the aggregate: there is no instance yet; make it static (companion object) or move it to the projection")
        if (kind == Kind.APPLY && !returnsUnit && payloadQn != aggregate.qualifiedName?.asString())
            return badShape(fn, "a return type '${payload?.declaration?.simpleName?.asString()}': apply returns Unit (mutates) or the aggregate")
        if (Param.AGGREGATE !in params && kind == Kind.APPLY && owner != Owner.AGGREGATE_INSTANCE)
            return badShape(fn, "no aggregate parameter: an apply outside the aggregate takes the aggregate")
        val catchAll = event.qualifiedName?.asString() in setOf("kotlin.Any", "java.lang.Object")
        if (!catchAll && isEventLike(event).not())
            return badShape(fn, "an event parameter of type '${event.simpleName.asString()}', which cannot be an event (a primitive, String, enum, collection or JDK type)")
        return Handler(kind, owner, name, eventName!!, event, params, isSuspend, returnsStage, returnsUnit, inherited, fn)
    }

    /** Only public methods get an error for a bad shape; a non-public one is just not a handler (as on .NET). */
    private fun badShape(fn: KSFunctionDeclaration, why: String): Handler? {
        if (isPublic(fn)) {
            val owner = (fn.parentDeclaration as? KSClassDeclaration)?.let { if (it.isCompanionObject) it.parentDeclaration else it }?.simpleName?.asString()
            logger.error("${Diag.BAD_SIGNATURE}: '$owner.${fn.simpleName.asString()}' is named like a projection handler but has $why. Fix the signature, or mark it @Ignore if it is not a handler.", fn)
        }
        return null
    }

    /** Public one-parameter constructors taking an event: implicit creates (event_constructor_becomes_implicit_create). */
    private fun eventConstructors(agg: KSClassDeclaration): List<Handler> {
        val out = ArrayList<Handler>()
        for (ctor in agg.getConstructors()) {
            if (ctor.parameters.size != 1 || hasAnnotation(ctor, Names.IGNORE)) continue
            val p = ctor.parameters[0].type.resolve()
            val d = p.declaration as? KSClassDeclaration ?: continue
            val qn = d.qualifiedName?.asString()
            if (qn == agg.qualifiedName?.asString() || qn == Names.ENVELOPE) continue // copy constructor / envelope
            if (!isEventLike(d) || isIdentityType(agg, p)) continue // StringIdentityConstructorTests
            if (!isPublic(ctor)) {
                val display = "${agg.simpleName.asString()}.${agg.simpleName.asString()}(${d.simpleName.asString()})"
                pendingNonPublic += Triple(display, ctor as KSNode, "Make it public if it should create the aggregate from that event.")
                continue
            }
            out += Handler(Kind.CREATE, Owner.CONSTRUCTOR, "<init>", qualified(d), d, listOf(Param.DATA), false, false, false, false, ctor)
        }
        return out
    }

    /** IsRegistrableDocumentType: not a primitive, String, enum, array, collection, Pair/Triple, or a JDK/Kotlin stdlib type. */
    private fun isEventLike(d: KSClassDeclaration): Boolean {
        val qn = d.qualifiedName?.asString() ?: return false
        if (d.classKind == ClassKind.ENUM_CLASS || d.classKind == ClassKind.ENUM_ENTRY) return false
        if (qn.startsWith("kotlin.") || qn.startsWith("java.") || qn.startsWith("javax.")) return false
        return true
    }

    private fun isIdentityType(agg: KSClassDeclaration, t: KSType): Boolean {
        val id = agg.getAllProperties().firstOrNull { it.simpleName.asString() == "id" } ?: return false
        return id.type.resolve().declaration.qualifiedName?.asString() == t.declaration.qualifiedName?.asString()
    }

    private fun dedupe(handlers: List<Handler>): List<Handler> {
        val seen = HashSet<String>()
        return handlers.filter { seen.add("${it.kind}:${it.owner}:${it.eventType}:${it.params}") }
    }

    // ---- explicit evolve's event set (Q4: declared, never scanned) ----

    /** The event types an explicit evolve handles: @Handles, else a sealed event parameter's leaves, else null (catch-all). */
    private fun evolveEventTypes(decl: KSClassDeclaration, evolve: KSFunctionDeclaration): List<KSClassDeclaration>? {
        val declared = classArgs(decl, Names.HANDLES) + classArgs(evolve, Names.HANDLES)
        if (declared.isNotEmpty()) return declared
        val p = evolve.parameters.firstOrNull { it.type.resolve().declaration.qualifiedName?.asString() != Names.SESSION } ?: return null
        val t = p.type.resolve()
        val d = (if (t.declaration.qualifiedName?.asString() == Names.ENVELOPE) t.arguments.firstOrNull()?.type?.resolve()?.declaration else t.declaration) as? KSClassDeclaration
            ?: return null
        if (Modifier.SEALED !in d.modifiers) return null
        return sealedLeaves(d)
    }

    fun sealedLeaves(d: KSClassDeclaration): List<KSClassDeclaration> =
        if (Modifier.SEALED in d.modifiers) d.getSealedSubclasses().flatMap { sealedLeaves(it).asSequence() }.toList()
        else if (d.isAbstract() || d.classKind == ClassKind.INTERFACE) emptyList() else listOf(d)

    // ---- identity, construction, visibility ----

    private fun hasIdentity(decl: KSClassDeclaration): Boolean =
        decl.getAllProperties().any { it.simpleName.asString() == "id" || hasAnnotation(it, Names.IDENTITY) } ||
            decl.getAllFunctions().any { (it.simpleName.asString() == "getId" || hasAnnotation(it, Names.IDENTITY)) && it.parameters.isEmpty() }

    private fun construction(agg: KSClassDeclaration): Construction {
        val noArg = agg.getConstructors().filter { c -> c.parameters.all { it.hasDefault } }.toList()
        if (noArg.isEmpty()) return Construction.None
        return if (noArg.any { isPublic(it) }) Construction.Direct else Construction.Reflective
    }

    /** UnnameableAggregateShapeTests: a generated top-level file cannot name a private/protected nested type. */
    private fun nameable(decl: KSClassDeclaration): Boolean {
        var c: KSDeclaration? = decl
        while (c is KSClassDeclaration) {
            if (c.isPrivate() || c.isProtected()) {
                val why = if (c === decl) "it is declared ${if (c.isPrivate()) "private" else "protected"}"
                else "its containing type '${c.simpleName.asString()}' is declared ${if (c.isPrivate()) "private" else "protected"}"
                logger.warn("${Diag.UNNAMEABLE}: No evolver is generated from '${decl.simpleName.asString()}' because $why, so a generated file cannot name it; make it internal or public.", decl)
                return false
            }
            if (c !== decl && Modifier.INNER in decl.modifiers) {
                logger.warn("${Diag.UNNAMEABLE}: No evolver is generated from '${decl.simpleName.asString()}' because it is an inner class of '${c.simpleName.asString()}'; make it a nested (non-inner) class.", decl)
                return false
            }
            c = c.parentDeclaration
        }
        return true
    }

    /** Public, or callable from a generated file in the same module and package (Kotlin internal, Java package-private). */
    private fun isPublic(d: KSDeclaration): Boolean =
        !(d.isPrivate() || d.isProtected())

    /** Is [d] or anything enclosing it `internal`? Then the generated evolver must be internal too. */
    fun anyInternal(d: KSDeclaration): Boolean {
        var c: KSDeclaration? = d
        while (c != null) { if (Modifier.INTERNAL in c.modifiers) return true; c = c.parentDeclaration }
        return false
    }

    private fun isValueClass(d: KSClassDeclaration) = Modifier.VALUE in d.modifiers || Modifier.INLINE in d.modifiers

    private fun hasAnnotation(a: KSAnnotated, qn: String) =
        a.annotations.any { it.annotationType.resolve().declaration.qualifiedName?.asString() == qn }

    private fun classArgs(a: KSAnnotated, qn: String): List<KSClassDeclaration> =
        a.annotations.filter { it.annotationType.resolve().declaration.qualifiedName?.asString() == qn }
            .flatMap { ann -> ann.arguments.flatMap { arg -> (arg.value as? List<*>)?.mapNotNull { (it as? KSType)?.declaration as? KSClassDeclaration } ?: emptyList() } }
            .toList()

    companion object {
        /** A resolved type as Kotlin source, keeping type arguments (`a.b.Doc<kotlin.Int>`). */
        fun render(t: KSType): String {
            val base = t.declaration.qualifiedName!!.asString()
            if (t.arguments.isEmpty()) return base
            return base + t.arguments.joinToString(", ", "<", ">") { a -> a.type?.resolve()?.let { render(it) } ?: "*" }
        }

        /** `a.b.Outer.Inner` from the declaration, which is how Kotlin names it. */
        fun qualified(d: KSClassDeclaration): String = d.qualifiedName!!.asString()

        fun isJava(d: KSClassDeclaration) = d.origin == Origin.JAVA || d.origin == Origin.JAVA_LIB
    }
}
