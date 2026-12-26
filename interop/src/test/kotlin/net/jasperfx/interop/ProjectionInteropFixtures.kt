package net.jasperfx.interop

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.grouping.FanoutMode
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.EventProjection
import net.jasperfx.projections.Handles
import net.jasperfx.projections.MultiStreamProjection
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession

// The JVM twins of ProjectionInteropFixtures.cs (#50), under the same simple names.

data class ProjStocked(val shelf: String, val count: Int)
data class ProjSpread(val shelves: List<String>, val count: Int)
data class ProjCleared(val shelf: String)
data class ProjMove(val journey: String, val step: Int)
data class ProjTravelled(val journey: String, val moves: List<ProjMove>)
data class ProjArrived(val visitor: String)
data class ProjLeft(val visitor: String)
class ProjGreeted(var visitor: String = "", var greeting: String? = null)

class ProjShelf {
    var id: String = ""
    var version: Int = 0
    var items: Int = 0
    var deliveries: Int = 0
}

@Handles(ProjStocked::class, ProjSpread::class)
class ProjShelfProjection : MultiStreamProjection<ProjShelf, String>() {
    init {
        identity(ProjStocked::class.java) { it.shelf }
        identities(ProjSpread::class.java) { it.shelves }
        identity(ProjCleared::class.java) { it.shelf }
        deleteEvent(ProjCleared::class.java)
    }

    override fun evolve(snapshot: ProjShelf?, id: String, event: EventEnvelope<*>): ProjShelf {
        val shelf = snapshot ?: ProjShelf()
        when (val e = event.data()) {
            is ProjStocked -> shelf.items += e.count
            is ProjSpread -> shelf.items += e.count
        }
        shelf.deliveries++
        return shelf
    }
}

class ProjTrail {
    var id: String = ""
    var steps: MutableList<Int> = ArrayList()
}

@Handles(ProjMove::class)
class ProjTrailProjection : MultiStreamProjection<ProjTrail, String>() {
    init {
        identity(ProjTravelled::class.java) { it.journey }
        fanOut(ProjTravelled::class.java) { it.moves }
    }

    override fun evolve(snapshot: ProjTrail?, id: String, event: EventEnvelope<*>): ProjTrail? =
        (event.data() as? ProjMove)?.let { e -> (snapshot ?: ProjTrail()).also { it.steps.add(e.step) } } ?: snapshot
}

class ProjEarlyTrail {
    var id: String = ""
    var steps: MutableList<Int> = ArrayList()
}

@Handles(ProjMove::class)
class ProjEarlyTrailProjection : MultiStreamProjection<ProjEarlyTrail, String>() {
    init {
        identity(ProjMove::class.java) { it.journey }
        fanOut(ProjTravelled::class.java, { it.moves }, FanoutMode.BEFORE_GROUPING)
    }

    override fun evolve(snapshot: ProjEarlyTrail?, id: String, event: EventEnvelope<*>): ProjEarlyTrail? =
        (event.data() as? ProjMove)?.let { e -> (snapshot ?: ProjEarlyTrail()).also { it.steps.add(e.step) } } ?: snapshot
}

class ProjVisitor {
    var id: String = ""
    var eventType: String = ""
    var greeting: String? = null
}

class ProjVisitorProjection : EventProjection() {
    init {
        projectEvent(ProjArrived::class.java) { e, operations ->
            operations.store(ProjVisitor().also { it.id = e.data().visitor; it.eventType = e.eventTypeName() })
        }
        project(ProjLeft::class.java) { e, operations -> operations.delete(ProjVisitor::class.java, e.visitor) }
        projectEvent(ProjGreeted::class.java) { e, operations ->
            operations.store(ProjVisitor().also { it.id = e.data().visitor; it.eventType = e.eventTypeName(); it.greeting = e.data().greeting })
        }
        registerPublishedType(ProjVisitor::class.java)
    }

    override fun enrichEvents(session: ProjectionSession, events: List<EventEnvelope<*>>) {
        for (e in events) (e.data() as? ProjGreeted)?.greeting = "enriched"
    }
}

object ProjectionInteropShapes {
    const val GUIDS = "projections-interop"
    const val KEYS = "projections-interop-string"

    /**
     * A shape of the console only: an inline event projection that starts a stream, which the JVM refuses, and a
     * multi-stream projection with conventional methods, which the JVM has not.
     */
    const val PROBES = "projections-interop-probes"

    val names: List<String> = listOf(GUIDS, KEYS)

    fun keyed(shape: String): Boolean = shape == KEYS

    fun configure(shape: String, options: StoreOptions.Builder) {
        options.events { events ->
            events.addEventTypes(listOf(ProjStocked::class.java, ProjSpread::class.java, ProjCleared::class.java, ProjTravelled::class.java,
                ProjArrived::class.java, ProjLeft::class.java, ProjGreeted::class.java))
            if (keyed(shape)) events.streamIdentity(StreamIdentity.AS_STRING)
        }
        options.projections {
            it.add(ProjShelfProjection(), ProjectionLifecycle.INLINE)
            it.add(ProjTrailProjection(), ProjectionLifecycle.INLINE)
            it.add(ProjEarlyTrailProjection(), ProjectionLifecycle.INLINE)
            it.add(ProjVisitorProjection(), ProjectionLifecycle.INLINE)
        }
    }
}
