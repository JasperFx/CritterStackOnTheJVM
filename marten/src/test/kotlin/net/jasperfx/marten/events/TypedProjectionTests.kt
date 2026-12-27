package net.jasperfx.marten.events

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.registerTagType
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** The events of a trip: the base type of the projections below. */
sealed interface TypedTripEvent
data class TypedTripStarted(val city: String = "") : TypedTripEvent
data class TypedTripLeg(val miles: Int = 0) : TypedTripEvent
data class TypedTripEnded(val reason: String = "") : TypedTripEvent

/** An event of the same streams that is not a [TypedTripEvent]. */
data class TypedTripNoted(val text: String = "")

data class TypedTripTag(val value: UUID)

class TypedTrip {
    var id: UUID = UUID(0L, 0L)
    var version: Long = 0
    var city: String = ""
    var miles: Int = 0
    var applied: Int = 0
}

/** Null when [event] ends the trip. The `when` reads [event] as what its type says, as an application's does. */
private fun evolveTrip(snapshot: TypedTrip?, event: TypedTripEvent): TypedTrip? {
    val trip = snapshot ?: TypedTrip()
    trip.applied++
    when (event) {
        is TypedTripStarted -> trip.city = event.city
        is TypedTripLeg -> trip.miles += event.miles
        is TypedTripEnded -> return null
    }
    return trip
}

/** The id is null in an aggregation by tags, which has no one stream. */
class TypedTripProjection : SingleStreamProjection<TypedTrip, UUID, TypedTripEvent>() {
    override fun evolve(snapshot: TypedTrip?, id: UUID?, event: EventEnvelope<out TypedTripEvent>): TypedTrip? = evolveTrip(snapshot, event.data())
}

class TypedTripAsyncProjection : SingleStreamProjection<TypedTrip, UUID, TypedTripEvent>() {
    override fun evolveAsync(snapshot: TypedTrip?, id: UUID?, session: ProjectionSession, event: EventEnvelope<out TypedTripEvent>): CompletionStage<TypedTrip?> {
        val data = event.data()
        return CompletableFuture.supplyAsync { evolveTrip(snapshot, data) }
    }
}

/** An interface anything may implement, so the store cannot tell which event types the projection handles. */
interface TypedCargoEvent
data class TypedCargoLoaded(val tons: Int = 0) : TypedCargoEvent

class TypedCargo {
    var id: UUID = UUID(0L, 0L)
    var version: Long = 0
    var tons: Int = 0
}

private fun loadCargo(snapshot: TypedCargo?, event: TypedCargoEvent): TypedCargo =
    (snapshot ?: TypedCargo()).also { it.tons += (event as TypedCargoLoaded).tons }

class TypedCargoProjection : SingleStreamProjection<TypedCargo, UUID, TypedCargoEvent>() {
    override fun evolve(snapshot: TypedCargo?, id: UUID, event: EventEnvelope<out TypedCargoEvent>): TypedCargo = loadCargo(snapshot, event.data())
}

class TypedCargoAsyncProjection : SingleStreamProjection<TypedCargo, UUID, TypedCargoEvent>() {
    override fun evolveAsync(snapshot: TypedCargo?, id: UUID, session: ProjectionSession, event: EventEnvelope<out TypedCargoEvent>): CompletionStage<TypedCargo?> =
        CompletableFuture.completedFuture(loadCargo(snapshot, event.data()))
}

class TypedEventLog {
    var id: UUID = UUID(0L, 0L)
    var seen: MutableList<String> = mutableListOf()
}

/** What it is handed, read without a cast to [E], which is a type variable where the store looks for it. */
abstract class TypedLogBase<E> : SingleStreamProjection<TypedEventLog, UUID, E>() {
    protected fun log(snapshot: TypedEventLog?, event: EventEnvelope<*>): TypedEventLog =
        (snapshot ?: TypedEventLog()).also { it.seen.add((event.data() as Any).javaClass.simpleName) }
}

class TypedLogProjection : TypedLogBase<TypedTripEvent>() {
    override fun evolve(snapshot: TypedEventLog?, id: UUID, event: EventEnvelope<out TypedTripEvent>): TypedEventLog = log(snapshot, event)
}

class TypedLogAsyncProjection : TypedLogBase<TypedTripEvent>() {
    override fun evolveAsync(snapshot: TypedEventLog?, id: UUID, session: ProjectionSession, event: EventEnvelope<out TypedTripEvent>): CompletionStage<TypedEventLog?> =
        CompletableFuture.completedFuture(log(snapshot, event))
}

/** Conventional methods, whose evolver the KSP processor generates. */
class ConventionalTypedTrip {
    var id: UUID = UUID(0L, 0L)
    var version: Long = 0
    var city: String = ""
    var miles: Int = 0

    fun apply(event: TypedTripStarted) { city = event.city }
    fun apply(event: TypedTripLeg) { miles += event.miles }
}

/** A type with an `evolve` of its own, which the KSP processor calls. */
class SelfEvolvingTrip {
    var id: UUID = UUID(0L, 0L)
    var version: Long = 0
    var city: String = ""
    var miles: Int = 0

    fun evolve(event: TypedTripEvent) {
        when (event) {
            is TypedTripStarted -> city = event.city
            is TypedTripLeg -> miles += event.miles
            is TypedTripEnded -> {}
        }
    }
}

/** The same, and asynchronous. */
class SelfEvolvingAsyncTrip {
    var id: UUID = UUID(0L, 0L)
    var version: Long = 0
    var city: String = ""
    var miles: Int = 0

    @Suppress("RedundantSuspendModifier")
    suspend fun evolve(event: TypedTripEvent) {
        when (event) {
            is TypedTripStarted -> city = event.city
            is TypedTripLeg -> miles += event.miles
            is TypedTripEnded -> {}
        }
    }
}

/** Where the event that is not a [TypedTripEvent] stands in a stream of four. */
enum class ForeignEvent(vararg val events: Any) {
    FIRST(TypedTripNoted("packed"), TypedTripStarted("Austin"), TypedTripLeg(5), TypedTripLeg(7)),
    MIDDLE(TypedTripStarted("Austin"), TypedTripLeg(5), TypedTripNoted("refuelled"), TypedTripLeg(7)),
    LAST(TypedTripStarted("Austin"), TypedTripLeg(5), TypedTripLeg(7), TypedTripNoted("parked")),
}

/** The two ways to write one by hand. */
enum class TypedForm(val trip: () -> SingleStreamProjection<*, *, *>, val cargo: () -> SingleStreamProjection<*, *, *>, val log: () -> SingleStreamProjection<*, *, *>) {
    EVOLVE(::TypedTripProjection, ::TypedCargoProjection, ::TypedLogProjection),
    EVOLVE_ASYNC(::TypedTripAsyncProjection, ::TypedCargoAsyncProjection, ::TypedLogAsyncProjection),
}

/**
 * A single-stream projection with an event base type, over streams that hold events of other types too (#55), in
 * `events_typed_projections`. It is handed the events of its base type; the others leave the aggregate as it was and
 * count for every version, as an event an `evolve` over `Any` ignores does. The JVM's own: in Marten an `Evolve` has
 * no event base type and is handed every event.
 */
class TypedProjectionTests : OneOffConfigurationsContext("events_typed_projections") {
    companion object {
        @JvmStatic
        fun streams(): List<Arguments> = TypedForm.entries.flatMap { form -> ForeignEvent.entries.map { Arguments.of(form, it) } }
    }

    private fun using(projection: SingleStreamProjection<*, *, *>, lifecycle: ProjectionLifecycle) {
        storeOptions { it.projections { p -> p.add(projection, lifecycle) } }
    }

    private fun start(vararg events: Any): UUID {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(streamId, *events); it.saveChanges() }
        return streamId
    }

    private fun append(streamId: UUID, vararg events: Any) {
        store.lightweightSession().use { it.events.append(streamId, *events); it.saveChanges() }
    }

    private fun <T : Any> stored(type: Class<T>, streamId: UUID): T? = store.querySession().use { it.load(type, streamId) }

    private fun assertTrip(version: Long, trip: TypedTrip?) {
        assertNotNull(trip)
        assertEquals("Austin", trip!!.city)
        assertEquals(12, trip.miles)
        assertEquals(3, trip.applied)
        assertEquals(version, trip.version)
    }

    @ParameterizedTest
    @MethodSource("streams")
    fun aggregate_stream(form: TypedForm, foreign: ForeignEvent) {
        using(form.trip(), ProjectionLifecycle.LIVE)
        val streamId = start(*foreign.events)

        assertTrip(4, session.events.aggregateStream<TypedTrip>(streamId))
    }

    @ParameterizedTest
    @MethodSource("streams")
    fun fetch_a_live_aggregate_for_writing(form: TypedForm, foreign: ForeignEvent) {
        using(form.trip(), ProjectionLifecycle.LIVE)
        val streamId = start(*foreign.events)

        val stream = session.events.fetchForWriting<TypedTrip>(streamId)
        assertTrip(4, stream.aggregate())
        assertEquals(4L, stream.currentVersion())

        stream.appendOne(TypedTripNoted("one more"))
        session.saveChanges()
        assertEquals(5L, session.events.fetchStreamState(streamId)!!.version())
    }

    @ParameterizedTest
    @MethodSource("streams")
    fun fetch_an_inline_aggregate_for_writing(form: TypedForm, foreign: ForeignEvent) {
        using(form.trip(), ProjectionLifecycle.INLINE)
        val streamId = start(*foreign.events)

        val stream = session.events.fetchForWriting<TypedTrip>(streamId)
        assertTrip(4, stream.aggregate())
        assertEquals(4L, stream.currentVersion())

        stream.appendMany(listOf(TypedTripNoted("one more"), TypedTripLeg(3)))
        session.saveChanges()
        val stored = stored(TypedTrip::class.java, streamId)!!
        assertEquals(15, stored.miles)
        assertEquals(6L, stored.version)
    }

    @ParameterizedTest
    @MethodSource("streams")
    fun an_inline_snapshot_of_one_save(form: TypedForm, foreign: ForeignEvent) {
        using(form.trip(), ProjectionLifecycle.INLINE)
        val streamId = start(*foreign.events)

        assertTrip(4, stored(TypedTrip::class.java, streamId))
    }

    @ParameterizedTest
    @EnumSource(TypedForm::class)
    fun an_inline_snapshot_of_several_saves(form: TypedForm) {
        using(form.trip(), ProjectionLifecycle.INLINE)
        val streamId = start(TypedTripStarted("Austin"))
        append(streamId, TypedTripNoted("before"), TypedTripLeg(5))
        append(streamId, TypedTripLeg(7), TypedTripNoted("after"))
        assertTrip(5, stored(TypedTrip::class.java, streamId))

        // a save with nothing the sealed base type permits is none of the projection's: the document is not written
        append(streamId, TypedTripNoted("alone"))
        assertTrip(5, stored(TypedTrip::class.java, streamId))
        assertEquals(6L, session.events.fetchStreamState(streamId)!!.version())
    }

    @ParameterizedTest
    @EnumSource(TypedForm::class)
    fun the_last_known_aggregate_of_an_ended_stream(form: TypedForm) {
        using(form.trip(), ProjectionLifecycle.LIVE)
        val streamId = start(TypedTripStarted("Austin"), TypedTripLeg(5), TypedTripNoted("a stop"), TypedTripLeg(7), TypedTripEnded("home"), TypedTripNoted("late"))

        assertNull(session.events.aggregateStream<TypedTrip>(streamId))
        assertTrip(4, session.events.aggregateStreamToLastKnown<TypedTrip>(streamId))
    }

    @ParameterizedTest
    @EnumSource(TypedForm::class)
    fun aggregate_by_tags(form: TypedForm) {
        storeOptions {
            it.events { events -> events.registerTagType<TypedTripTag>("typed_trip") }
            it.projections { p -> p.add(form.trip(), ProjectionLifecycle.LIVE) }
        }
        val tag = TypedTripTag(UUID.randomUUID())
        session.events.startStream(UUID.randomUUID(), *ForeignEvent.MIDDLE.events.map { session.events.buildEvent(it).withTag(tag) }.toTypedArray())
        session.saveChanges()

        assertTrip(4, session.events.aggregateByTags(TypedTrip::class.java, EventTagQuery.forTag(tag)))
    }

    @ParameterizedTest
    @EnumSource(TypedForm::class)
    fun an_open_interface_as_the_base_type(form: TypedForm) {
        using(form.cargo(), ProjectionLifecycle.INLINE)
        val streamId = start(TypedTripNoted("first"), TypedCargoLoaded(3), TypedTripNoted("middle"), TypedCargoLoaded(4), TypedTripNoted("last"))

        val stored = stored(TypedCargo::class.java, streamId)!!
        assertEquals(7, stored.tons)
        assertEquals(5L, stored.version)
        assertEquals(7, session.events.aggregateStream<TypedCargo>(streamId)!!.tons)

        // nothing of the projection's yet: there is no aggregate, so no document
        val other = start(TypedTripNoted("alone"))
        assertNull(stored(TypedCargo::class.java, other))
    }

    /** The store reads the base type where [SingleStreamProjection] is extended. A type variable there names none, and nothing is left out. */
    @ParameterizedTest
    @EnumSource(TypedForm::class)
    fun behind_a_generic_base_class_every_event_is_handed_over(form: TypedForm) {
        using(form.log(), ProjectionLifecycle.LIVE)
        val streamId = start(*ForeignEvent.MIDDLE.events)

        assertEquals(listOf("TypedTripStarted", "TypedTripLeg", "TypedTripNoted", "TypedTripLeg"), session.events.aggregateStream<TypedEventLog>(streamId)!!.seen)
    }

    @ParameterizedTest
    @EnumSource(ForeignEvent::class)
    fun conventional_methods_ignore_an_event_they_do_not_name(foreign: ForeignEvent) {
        val streamId = start(*foreign.events)

        val trip = session.events.aggregateStream<ConventionalTypedTrip>(streamId)!!
        assertEquals("Austin", trip.city)
        assertEquals(12, trip.miles)
        assertEquals(4L, trip.version)
    }

    @ParameterizedTest
    @EnumSource(ForeignEvent::class)
    fun a_type_with_an_evolve_of_its_own(foreign: ForeignEvent) {
        storeOptions {
            it.projections { p -> p.snapshot(SelfEvolvingTrip::class.java, SnapshotLifecycle.INLINE).snapshot(SelfEvolvingAsyncTrip::class.java, SnapshotLifecycle.INLINE) }
        }
        val streamId = start(*foreign.events)

        for (trip in listOf(session.events.aggregateStream<SelfEvolvingTrip>(streamId)!!, stored(SelfEvolvingTrip::class.java, streamId)!!)) {
            assertEquals("Austin", trip.city)
            assertEquals(12, trip.miles)
            assertEquals(4L, trip.version)
        }
        for (trip in listOf(session.events.aggregateStream<SelfEvolvingAsyncTrip>(streamId)!!, stored(SelfEvolvingAsyncTrip::class.java, streamId)!!)) {
            assertEquals("Austin", trip.city)
            assertEquals(12, trip.miles)
            assertEquals(4L, trip.version)
        }
    }
}
