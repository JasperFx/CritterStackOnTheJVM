package critterstack.projections

import critterstack.events.EventEnvelope

/**
 * The async evolver the KSP processor generates when any conventional method is `suspend`, returns a
 * `CompletionStage`, or takes a [ProjectionSession]: Marten's `IGeneratedAsyncEvolver`. Kotlin-only by nature;
 * a Java user's async path is [SingleStreamProjection.evolveAsync].
 */
interface SuspendEvolver<S> {
    suspend fun evolve(snapshot: S?, id: Any?, session: ProjectionSession?, event: EventEnvelope<*>): S?
    fun handledEventTypes(): Set<Class<*>>
}

/** The generated async evolver for a self-aggregating type. */
@Suppress("UNCHECKED_CAST")
fun <S : Any> suspendEvolverFor(type: Class<S>): SuspendEvolver<S> =
    Evolvers.generatedFor(type, null) as? SuspendEvolver<S>
        ?: throw IllegalArgumentException("No generated async evolver for ${type.name} (is it async, and is the KSP processor applied?)")

/** The generated async evolver for a projection instance. */
@Suppress("UNCHECKED_CAST")
fun <S : Any> suspendEvolverForProjection(projection: Any): SuspendEvolver<S> =
    Evolvers.generatedFor(projection.javaClass, projection) as? SuspendEvolver<S>
        ?: throw IllegalArgumentException("No generated async evolver for ${projection.javaClass.name}")
