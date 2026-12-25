package net.jasperfx.interop

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.StoreOptions
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import java.util.UUID

// The first event slice (#8): the JVM twins of interop/dotnet/MartenInterop/EventSliceFixtures.cs, under the same
// simple names, so that an event either runtime appended is found by the other through its alias (trip_started,
// trip_leg, trip_ended). The .NET shapes store camel-cased JSON, which is what the JVM store writes by default, so
// no member takes an annotation.

data class TripStarted(val rider: String = "", val seats: Int = 0)

data class TripLeg(val kilometres: Int = 0)

data class TripEnded(val paid: Boolean = false)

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

    /** The events alone, every aggregate live: `ConfigureLive`, for Guid stream ids and for string keys. */
    fun configureLive(options: StoreOptions.Builder, keyed: Boolean) {
        options.events { events ->
            events.addEventTypes(eventTypes)
            if (keyed) events.streamIdentity(StreamIdentity.AS_STRING)
        }
        if (keyed) options.projections { it.add(InteropKeyedTripLogProjection(), ProjectionLifecycle.LIVE) }
    }
}
