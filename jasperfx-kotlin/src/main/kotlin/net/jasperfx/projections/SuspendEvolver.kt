package net.jasperfx.projections

import net.jasperfx.events.EventEnvelope
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * The async evolver the KSP processor generates when any conventional method is `suspend`, returns a
 * `CompletionStage`, or takes a [ProjectionSession]: Marten's `IGeneratedAsyncEvolver`. Kotlin-only by nature;
 * a Java user's async path is [SingleStreamProjection.evolveAsync].
 *
 * It is an [AsyncEvolver] too, the form a store runs (#46): [evolveAsync] starts the coroutine on the calling
 * thread, in no dispatcher of its own, and completes the stage with what [evolve] returns or throws. A handler
 * that never suspends has completed the stage when the call returns.
 */
interface SuspendEvolver<S> : AsyncEvolver<S> {
    suspend fun evolve(snapshot: S?, id: Any?, session: ProjectionSession?, event: EventEnvelope<*>): S?
    override fun handledEventTypes(): Set<Class<*>>

    override fun evolveAsync(snapshot: S?, id: Any?, session: ProjectionSession?, event: EventEnvelope<*>): CompletionStage<S?> {
        val result = CompletableFuture<S?>()
        val body: suspend () -> S? = { evolve(snapshot, id, session, event) }
        body.startCoroutine(Continuation(EmptyCoroutineContext) { outcome ->
            outcome.fold({ result.complete(it) }, { result.completeExceptionally(it) })
        })
        return result
    }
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
