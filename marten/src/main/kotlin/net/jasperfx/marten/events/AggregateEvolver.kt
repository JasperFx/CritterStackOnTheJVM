package net.jasperfx.marten.events

import net.jasperfx.events.EventEnvelope
import net.jasperfx.internal.EventBaseType
import net.jasperfx.projections.AsyncEvolver
import net.jasperfx.projections.Evolver
import net.jasperfx.projections.Evolvers
import net.jasperfx.projections.HandledEvents
import net.jasperfx.projections.InvalidProjectionException
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.projections.SingleStreamProjection
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException

/**
 * How the store applies one event to an aggregate (#46), whatever wrote the logic:
 *
 * - a synchronous evolver: an explicit `evolve` of a [SingleStreamProjection], or the one the KSP processor
 *   generated from conventional methods. The session is not handed over, because nothing asked for it;
 * - an asynchronous one: a projection that overrides `evolveAsync`, or a generated [AsyncEvolver] (a `suspend`
 *   handler, one returning a `CompletionStage`, one taking a [ProjectionSession]). **The store runs it to its end on
 *   the calling thread before it applies the next event,** JasperFx's `await` of each `EvolveAsync`: the core is
 *   blocking, on virtual threads, so waiting is the thread's own. What the handler throws comes out as it was thrown.
 *
 * Built once per aggregate type and kept by the store's [EventStorage]; it holds no state of a call.
 */
internal abstract class AggregateEvolver<T : Any> {
    /** Null [snapshot]: no aggregate yet. Null out: there is none after [event]. */
    abstract fun evolve(snapshot: T?, id: Any?, session: ProjectionSession, event: EventEnvelope<*>): T?

    /** The event types handled; empty is every event. */
    abstract fun handledEventTypes(): Set<Class<*>>

    private class Synchronous<T : Any>(private val evolver: Evolver<T>) : AggregateEvolver<T>() {
        override fun evolve(snapshot: T?, id: Any?, session: ProjectionSession, event: EventEnvelope<*>): T? = evolver.evolve(snapshot, id, event)
        override fun handledEventTypes(): Set<Class<*>> = evolver.handledEventTypes()
    }

    private class Asynchronous<T : Any>(private val evolver: AsyncEvolver<T>) : AggregateEvolver<T>() {
        override fun evolve(snapshot: T?, id: Any?, session: ProjectionSession, event: EventEnvelope<*>): T? =
            finish(evolver.evolveAsync(snapshot, id, session, event))
        override fun handledEventTypes(): Set<Class<*>> = evolver.handledEventTypes()
    }

    /** A projection written by hand that overrides `evolveAsync`. Like an explicit `evolve`, it is handed the events of its base type only (#55). */
    private class ExplicitAsynchronous<T : Any>(
        private val projection: SingleStreamProjection<T, Any?, Any?>,
        private val handled: Set<Class<*>>,
        private val baseType: EventBaseType,
    ) : AggregateEvolver<T>() {
        override fun evolve(snapshot: T?, id: Any?, session: ProjectionSession, event: EventEnvelope<*>): T? =
            if (baseType.includes(event)) finish(projection.evolveAsync(snapshot, id, session, event)) else snapshot
        override fun handledEventTypes(): Set<Class<*>> = handled
    }

    companion object {
        /** The evolver of [type]: [projection] when one is registered for it, else what was generated for the type itself. */
        @Suppress("UNCHECKED_CAST")
        fun <T : Any> of(type: Class<T>, projection: SingleStreamProjection<*, *, *>?): AggregateEvolver<T> {
            if (projection == null) {
                return when (val generated = Evolvers.generatedFor(type, null)) {
                    is AsyncEvolver<*> -> Asynchronous(generated as AsyncEvolver<T>)
                    // an Evolver, or nothing generated: Evolvers says which class is missing
                    else -> Synchronous(Evolvers.forAggregate(type))
                }
            }
            val generated = Evolvers.generatedFor(projection.javaClass, projection)
            if (generated is AsyncEvolver<*>) return Asynchronous(generated as AsyncEvolver<T>)
            if (generated == null && overridesEvolveAsync(projection.javaClass)) {
                return ExplicitAsynchronous(projection as SingleStreamProjection<T, Any?, Any?>, HandledEvents.of(projection.javaClass), EventBaseType.of(projection.javaClass))
            }
            return Synchronous(Evolvers.forProjection(projection))
        }

        /**
         * Refuse a [projection] that has nothing to apply an event with, or two ways of doing it (#50): JasperFx's
         * `AssembleAndAssertValidity`, for the projections nothing was generated for.
         */
        fun assertAppliesEvents(projection: SingleStreamProjection<*, *, *>) {
            val type = projection.javaClass
            if (Evolvers.generatedFor(type, projection) != null) return
            val async = overridesEvolveAsync(type)
            val sync = overrides(type, "evolve", 3)
            if (sync && async) throw InvalidProjectionException("Only one of these methods can be overridden: evolve, evolveAsync")
            if (!sync && !async) throw InvalidProjectionException(
                "${type.name} applies no events: override evolve or evolveAsync, or give it conventional create and apply methods and " +
                    "apply the jasperfx-ksp processor to the module that declares it")
        }

        private fun overridesEvolveAsync(type: Class<*>): Boolean = overrides(type, "evolveAsync", 4)

        /** True when a class between [type] and [SingleStreamProjection] declares [method] with that many parameters. */
        private fun overrides(type: Class<*>, method: String, parameters: Int): Boolean {
            var current: Class<*>? = type
            while (current != null && current != SingleStreamProjection::class.java) {
                if (current.declaredMethods.any { it.name == method && !it.isBridge && !it.isSynthetic && it.parameterCount == parameters }) return true
                current = current.superclass
            }
            return false
        }

        /** Wait for [stage] on this thread, and rethrow what the handler threw, not the wrapper around it. */
        private fun <T> finish(stage: CompletionStage<T>?): T? {
            if (stage == null) return null
            val future = stage.toCompletableFuture()
            try {
                return if (future.isDone && !future.isCompletedExceptionally) future.getNow(null) else future.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } catch (e: CompletionException) {
                throw e.cause ?: e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            }
        }
    }
}
