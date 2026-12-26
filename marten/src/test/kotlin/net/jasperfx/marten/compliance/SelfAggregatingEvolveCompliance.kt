package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.compliance.fixture.ComplianceEvolveFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.aggregateStream
import net.jasperfx.projections.ProjectionSession
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- Evolve events and aggregates ----

class EvolveAEvent

class EvolveBEvent

class EvolveCEvent

/**
 * Mutable aggregate using `evolve(e: EventEnvelope<*>)`: switches on the event in its wrapper. C# switches on the
 * wrapper's type argument (`IEvent<EvolveAEvent>`), which the JVM erases, so the twin switches on the wrapper's data.
 */
class MutableIEventEvolveAggregate {
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
    var bCount: Int = 0
    var cCount: Int = 0

    fun evolve(e: EventEnvelope<*>) {
        when (e.data()) {
            is EvolveAEvent -> aCount++
            is EvolveBEvent -> bCount++
            is EvolveCEvent -> cCount++
        }
    }
}

/** Mutable aggregate using `evolve(o: Any)`: switches on the event data. */
class MutableObjectEvolveAggregate {
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
    var bCount: Int = 0
    var cCount: Int = 0

    fun evolve(o: Any) {
        when (o) {
            is EvolveAEvent -> aCount++
            is EvolveBEvent -> bCount++
            is EvolveCEvent -> cCount++
        }
    }
}

/**
 * Immutable aggregate whose `evolve(e: EventEnvelope<*>)` returns a new instance. The C# record's `Id` is
 * `init`-only and the store sets it all the same; a JVM store writes only a settable id member, so the id is a `var`.
 */
data class ImmutableIEventEvolveAggregate(var id: UUID = UUID(0L, 0L), val aCount: Int = 0, val bCount: Int = 0, val cCount: Int = 0) {
    fun evolve(e: EventEnvelope<*>): ImmutableIEventEvolveAggregate = when (e.data()) {
        is EvolveAEvent -> copy(aCount = aCount + 1)
        is EvolveBEvent -> copy(bCount = bCount + 1)
        is EvolveCEvent -> copy(cCount = cCount + 1)
        else -> this
    }
}

/** Immutable aggregate whose `evolve(o: Any)` returns a new instance. */
data class ImmutableObjectEvolveAggregate(var id: UUID = UUID(0L, 0L), val aCount: Int = 0, val bCount: Int = 0, val cCount: Int = 0) {
    fun evolve(o: Any): ImmutableObjectEvolveAggregate = when (o) {
        is EvolveAEvent -> copy(aCount = aCount + 1)
        is EvolveBEvent -> copy(bCount = bCount + 1)
        is EvolveCEvent -> copy(cCount = cCount + 1)
        else -> this
    }
}

/**
 * Mutable aggregate using an asynchronous `evolveAsync(e, session)`: C#'s `Task EvolveAsync(IEvent e, IQuerySession
 * session)`. The session is the JVM's [ProjectionSession], which the store hands over.
 */
class AsyncEvolveAggregate {
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
    var bCount: Int = 0

    @Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier")
    suspend fun evolveAsync(e: EventEnvelope<*>, session: ProjectionSession) {
        when (e.data()) {
            is EvolveAEvent -> aCount++
            is EvolveBEvent -> bCount++
        }
    }
}

/** Immutable aggregate using an asynchronous `evolveAsync(e, session)` that returns a new instance. */
data class ImmutableAsyncEvolveAggregate(var id: UUID = UUID(0L, 0L), val aCount: Int = 0, val bCount: Int = 0) {
    @Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier")
    suspend fun evolveAsync(e: EventEnvelope<*>, session: ProjectionSession): ImmutableAsyncEvolveAggregate = when (e.data()) {
        is EvolveAEvent -> copy(aCount = aCount + 1)
        is EvolveBEvent -> copy(bCount = bCount + 1)
        else -> this
    }
}

/**
 * Behaviour of self-aggregating types that use the `evolve` / `evolveAsync` conventions instead of `apply` /
 * `create`: JasperFx.Events.ComplianceTests' `Suites/SelfAggregatingEvolveCompliance.cs` at JasperFx 3.35.0. The KSP
 * processor generates an evolver that delegates to the type's own method.
 *
 * Every inline case asserts the *persisted* document, loaded by its id, rather than folding the stream again:
 * folding again would pass even if the inline projection never wrote anything.
 */
class SelfAggregatingEvolveCompliance : EventStoreComplianceSuite<ComplianceEvolveFixture>(ComplianceEvolveFixture::class.java) {
    @Test
    fun mutable_ievent_evolve_inline() {
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EvolveAEvent(), EvolveBEvent(), EvolveAEvent(), EvolveCEvent())
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.load(MutableIEventEvolveAggregate::class.java, streamId))
        assertEquals(2, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
        assertEquals(1, aggregate.cCount)
    }

    @Test
    fun mutable_object_evolve_inline() {
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EvolveAEvent(), EvolveBEvent(), EvolveCEvent(), EvolveCEvent())
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.load(MutableObjectEvolveAggregate::class.java, streamId))
        assertEquals(1, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
        assertEquals(2, aggregate.cCount)
    }

    @Test
    fun immutable_ievent_evolve_inline() {
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EvolveAEvent(), EvolveAEvent(), EvolveBEvent())
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.load(ImmutableIEventEvolveAggregate::class.java, streamId))
        assertEquals(2, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
        assertEquals(0, aggregate.cCount)
    }

    @Test
    fun immutable_object_evolve_inline() {
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EvolveBEvent(), EvolveCEvent(), EvolveAEvent())
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.load(ImmutableObjectEvolveAggregate::class.java, streamId))
        assertEquals(1, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
        assertEquals(1, aggregate.cCount)
    }

    @Test
    fun async_evolve_inline() {
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EvolveAEvent(), EvolveAEvent(), EvolveBEvent())
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.load(AsyncEvolveAggregate::class.java, streamId))
        assertEquals(2, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
    }

    @Test
    fun immutable_async_evolve_inline() {
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EvolveAEvent(), EvolveBEvent(), EvolveAEvent())
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.load(ImmutableAsyncEvolveAggregate::class.java, streamId))
        assertEquals(2, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
    }

    @Test
    fun mutable_ievent_evolve_with_append_to_existing_stream() {
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EvolveAEvent(), EvolveBEvent())
        session.saveChanges()

        session.events.append(streamId, EvolveAEvent(), EvolveCEvent())
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.load(MutableIEventEvolveAggregate::class.java, streamId))
        assertEquals(2, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
        assertEquals(1, aggregate.cCount)
    }

    @Test
    fun live_aggregation_with_evolve() {
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EvolveAEvent(), EvolveBEvent(), EvolveCEvent())
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.events.aggregateStream<MutableIEventEvolveAggregate>(streamId))
        assertEquals(1, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
        assertEquals(1, aggregate.cCount)
    }
}
