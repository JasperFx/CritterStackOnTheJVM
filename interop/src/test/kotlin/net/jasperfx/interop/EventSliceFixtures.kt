package net.jasperfx.interop

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.Version
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import java.util.UUID

// The first event slice (#8): the JVM twins of interop/dotnet/MartenInterop/EventSliceFixtures.cs, under the same
// simple names, so that an event either runtime appended is found by the other through its alias (trip_started,
// trip_leg, trip_ended). The .NET shapes store camel-cased JSON, which is what the JVM store writes by default, so
// no member takes an annotation.

data class TripStarted(val rider: String = "", val seats: Int = 0)

data class TripLeg(val kilometres: Int = 0)

data class TripEnded(val paid: Boolean = false)

/**
 * An inline snapshot of a self-aggregating type whose version member is an `int` found by its name: the twin of
 * .NET's `InteropTrip`. Its evolver is the one the KSP processor generates.
 */
class InteropTrip {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var rider: String = ""
    var legs: Int = 0
    var kilometres: Int = 0
    var ended: Boolean = false

    fun apply(e: TripLeg) {
        legs++
        kilometres += e.kilometres
    }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: TripEnded) { ended = true }

    companion object {
        @JvmStatic
        fun create(e: TripStarted): InteropTrip = InteropTrip().also { it.rider = e.rider }
    }
}

/** An inline snapshot written by a projection with an explicit `evolve`, whose version member is a `long`: .NET's `InteropTripTotal`. */
class InteropTripTotal(var id: UUID = UUID(0L, 0L), var version: Long = 0, var kilometres: Int = 0)

class InteropTripTotalProjection : SingleStreamProjection<InteropTripTotal, UUID, Any>() {
    override fun evolve(snapshot: InteropTripTotal?, id: UUID, event: EventEnvelope<out Any>): InteropTripTotal? = when (val data = event.data()) {
        is TripStarted -> snapshot ?: InteropTripTotal(id)
        is TripLeg -> (snapshot ?: InteropTripTotal(id)).also { it.kilometres += data.kilometres }
        else -> snapshot
    }
}

/**
 * An inline snapshot that says it is revisioned: .NET's `InteropTripMeter : IRevisioned`, an `int` revision, which
 * on the JVM is an `int` member annotated `@Version`. It takes `TripLeg` only.
 */
class InteropTripMeter {
    var id: UUID = UUID(0L, 0L)
    @Version var version: Int = 0
    var legs: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: TripLeg) { legs++ }
}

/** An inline snapshot with no version member at all, which takes `TripEnded` only: .NET's `InteropTripFlag`. */
class InteropTripFlag {
    var id: UUID = UUID(0L, 0L)
    var ended: Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: TripEnded) { ended = true }
}

/** The twin of .NET's `InteropKeyedTrip`, for a store whose streams are named by a string. */
class InteropKeyedTrip {
    var id: String = ""
    var version: Int = 0
    var rider: String = ""
    var legs: Int = 0
    var kilometres: Int = 0
    var ended: Boolean = false

    fun apply(e: TripLeg) {
        legs++
        kilometres += e.kilometres
    }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: TripEnded) { ended = true }

    companion object {
        @JvmStatic
        fun create(e: TripStarted): InteropKeyedTrip = InteropKeyedTrip().also { it.rider = e.rider }
    }
}

/** The twin of .NET's `InteropKeyedTripTotal`. */
class InteropKeyedTripTotal(var id: String = "", var version: Long = 0, var kilometres: Int = 0)

class InteropKeyedTripTotalProjection : SingleStreamProjection<InteropKeyedTripTotal, String, Any>() {
    override fun evolve(snapshot: InteropKeyedTripTotal?, id: String, event: EventEnvelope<out Any>): InteropKeyedTripTotal? = when (val data = event.data()) {
        is TripStarted -> snapshot ?: InteropKeyedTripTotal(id)
        is TripLeg -> (snapshot ?: InteropKeyedTripTotal(id)).also { it.kilometres += data.kilometres }
        else -> snapshot
    }
}

/**
 * Never registered: aggregated live by its conventional methods, whose evolver the KSP processor generates. The
 * twin of .NET's `InteropTripLog`.
 */
class InteropTripLog {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var events: Int = 0
    var rider: String = ""

    fun apply(e: TripStarted) {
        events++
        rider = e.rider
    }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: TripLeg) { events++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: TripEnded) { events++ }
}

/** The twin of .NET's `InteropKeyedTripLog`, for a store whose streams are named by a string. */
class InteropKeyedTripLog(var id: String = "", var version: Int = 0, var events: Int = 0, var rider: String = "")

/**
 * The path every language has: the keyed log is built by an explicit `evolve`, registered for live aggregation,
 * where .NET's twin has conventional methods. Both count the events and keep the rider.
 */
class InteropKeyedTripLogProjection : SingleStreamProjection<InteropKeyedTripLog, String, Any>() {
    override fun evolve(snapshot: InteropKeyedTripLog?, id: String, event: EventEnvelope<out Any>): InteropKeyedTripLog? {
        val log = snapshot ?: InteropKeyedTripLog()
        when (val data = event.data()) {
            is TripStarted -> { log.events++; log.rider = data.rider }
            is TripLeg, is TripEnded -> log.events++
            else -> {}
        }
        return log
    }
}

/** The JVM store's settings for the event-slice shapes, as `EventSliceShapes` in EventSliceFixtures.cs. */
object EventSliceShapes {
    private val eventTypes: List<Class<*>> = listOf(TripStarted::class.java, TripLeg::class.java, TripEnded::class.java)

    /**
     * `Configure` and `ConfigureKeyed`: the inline snapshots of the fixtures, four for Guid stream ids and two for
     * string keys, registered in .NET's order. The log stays live.
     */
    fun configure(options: StoreOptions.Builder, keyed: Boolean) {
        configureLive(options, keyed)
        options.projections { projections ->
            if (keyed) {
                projections.snapshot(InteropKeyedTrip::class.java, SnapshotLifecycle.INLINE)
                projections.add(InteropKeyedTripTotalProjection(), ProjectionLifecycle.INLINE)
            } else {
                projections.snapshot(InteropTrip::class.java, SnapshotLifecycle.INLINE)
                projections.add(InteropTripTotalProjection(), ProjectionLifecycle.INLINE)
                projections.snapshot(InteropTripMeter::class.java, SnapshotLifecycle.INLINE)
                projections.snapshot(InteropTripFlag::class.java, SnapshotLifecycle.INLINE)
            }
        }
    }

    /** The events alone, every aggregate live: `ConfigureLive`, for Guid stream ids and for string keys. */
    fun configureLive(options: StoreOptions.Builder, keyed: Boolean) {
        options.events { events ->
            events.addEventTypes(eventTypes)
            if (keyed) events.streamIdentity(StreamIdentity.AS_STRING)
        }
        if (keyed) options.projections { it.add(InteropKeyedTripLogProjection(), ProjectionLifecycle.LIVE) }
    }
}
