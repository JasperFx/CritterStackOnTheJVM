package net.jasperfx.interop

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.SoftDeleted
import net.jasperfx.marten.StoreOptions
import net.jasperfx.projections.DeleteOn
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import java.util.UUID

// What an aggregation does where no shared compliance fact says (#46): the JVM twins of
// interop/dotnet/MartenInterop/AggregationEdgeFixtures.cs, under the same simple names. Every aggregate counts what
// was called on it, so an answer says which methods ran. The conventional methods here go through the evolvers the
// KSP processor generates, as .NET's go through its source generator's.

class EdgeA

class EdgeB

class EdgeC

open class EdgeBase

class EdgeDerived : EdgeBase()

/** .NET's `IEdgeMarker`. */
interface EdgeMarker

class EdgeMarked : EdgeMarker

class EdgeDerivedMarked : EdgeBase(), EdgeMarker

/** An event with a `create` and no `apply` of its own, arriving when the aggregate exists. */
class EdgeCreateOnly {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var bumps: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeB) { bumps++ }

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: EdgeA): EdgeCreateOnly = EdgeCreateOnly().also { it.created = 1 }
    }
}

/** `create` takes the derived event, `apply` its base. */
class EdgeBaseApply {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var baseApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase) { baseApplied++ }

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: EdgeDerived): EdgeBaseApply = EdgeBaseApply().also { it.created = 1 }
    }
}

/** `create` takes the base event, `apply` the derived one. */
class EdgeBaseCreate {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var derivedApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeDerived) { derivedApplied++ }

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: EdgeBase): EdgeBaseCreate = EdgeBaseCreate().also { it.created = 1 }
    }
}

/** `apply` for a base class and for the class derived from it. */
class EdgeBaseAndDerived {
    var id: UUID = UUID(0L, 0L)
    var baseApplied: Int = 0
    var derivedApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase) { baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeDerived) { derivedApplied++ }
}

/** `apply` for an interface, declared ahead of the `apply` for a class; an event can be both. */
class EdgeInterfaceFirst {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker) { markerApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase) { baseApplied++ }
}

/** The same two, the class first. */
class EdgeClassFirst {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase) { baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker) { markerApplied++ }
}

/** A self-aggregating type that ends on an event by a conventional `shouldDelete`. Aggregated live. */
class EdgeEndsLive {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var bumps: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeB) { bumps++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: EdgeA): EdgeEndsLive = EdgeEndsLive().also { it.starts = 1 }
    }
}

/** The same as an inline snapshot. */
class EdgeEndsInline {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var bumps: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeB) { bumps++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: EdgeA): EdgeEndsInline = EdgeEndsInline().also { it.starts = 1 }
    }
}

/** The same as an inline snapshot whose document type is soft-deleted. */
@SoftDeleted
class EdgeEndsSoftly {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var bumps: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeB) { bumps++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: EdgeA): EdgeEndsSoftly = EdgeEndsSoftly().also { it.starts = 1 }
    }
}

class EdgeDeletedLive {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var bumps: Int = 0
}

/** A projection that ends on an event: .NET's `DeleteEvent<EdgeC>()` in the constructor is `@DeleteOn`. Registered live. */
@DeleteOn(EdgeC::class)
class EdgeDeletedLiveProjection : SingleStreamProjection<EdgeDeletedLive, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun create(e: EdgeA): EdgeDeletedLive = EdgeDeletedLive().also { it.starts = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeB, doc: EdgeDeletedLive) { doc.bumps++ }
}

class EdgeDeletedInline {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var bumps: Int = 0
}

/** The same, registered inline. */
@DeleteOn(EdgeC::class)
class EdgeDeletedInlineProjection : SingleStreamProjection<EdgeDeletedInline, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun create(e: EdgeA): EdgeDeletedInline = EdgeDeletedInline().also { it.starts = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeB, doc: EdgeDeletedInline) { doc.bumps++ }
}

class EdgeEvolvedInline {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var bumps: Int = 0
}

/** An explicit `evolve` that answers null on the ending event: the path every language has. Inline. */
class EdgeEvolvedInlineProjection : SingleStreamProjection<EdgeEvolvedInline, UUID, Any>() {
    override fun evolve(snapshot: EdgeEvolvedInline?, id: UUID, event: EventEnvelope<out Any>): EdgeEvolvedInline? = when (event.data()) {
        is EdgeA -> (snapshot ?: EdgeEvolvedInline()).also { it.starts++ }
        is EdgeB -> snapshot?.also { it.bumps++ }
        is EdgeC -> null
        else -> snapshot
    }
}

class EdgeEvolvedLive {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var bumps: Int = 0
}

/** The same explicit `evolve`, registered live. */
class EdgeEvolvedLiveProjection : SingleStreamProjection<EdgeEvolvedLive, UUID, Any>() {
    override fun evolve(snapshot: EdgeEvolvedLive?, id: UUID, event: EventEnvelope<out Any>): EdgeEvolvedLive? = when (event.data()) {
        is EdgeA -> (snapshot ?: EdgeEvolvedLive()).also { it.starts++ }
        is EdgeB -> snapshot?.also { it.bumps++ }
        is EdgeC -> null
        else -> snapshot
    }
}

// The dispatch aggregates again, on each of the other paths the .NET generator has: a self-aggregating type with a
// `shouldDelete`, a projection class, a projection class with a `shouldDelete` and one that deletes on an event.

/** `create` takes the derived event, `apply` its base, on a self-aggregating type that also has a `shouldDelete`. */
class EdgeBaseApplyEnding {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var baseApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase) { baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: EdgeDerived): EdgeBaseApplyEnding = EdgeBaseApplyEnding().also { it.created = 1 }
    }
}

class EdgeBaseApplyProjected {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var baseApplied: Int = 0
}

/** `create` takes the derived event, `apply` its base, on a projection class. */
class EdgeBaseApplyProjectedProjection : SingleStreamProjection<EdgeBaseApplyProjected, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun create(e: EdgeDerived): EdgeBaseApplyProjected = EdgeBaseApplyProjected().also { it.created = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeBaseApplyProjected) { doc.baseApplied++ }
}

class EdgeBaseApplyProjectedEnding {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var baseApplied: Int = 0
}

/** `create` takes the derived event, `apply` its base, on a projection class that also has a `shouldDelete`. */
class EdgeBaseApplyProjectedEndingProjection : SingleStreamProjection<EdgeBaseApplyProjectedEnding, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun create(e: EdgeDerived): EdgeBaseApplyProjectedEnding = EdgeBaseApplyProjectedEnding().also { it.created = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeBaseApplyProjectedEnding) { doc.baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true
}

class EdgeBaseApplyProjectedDeleting {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var baseApplied: Int = 0
}

/** `create` takes the derived event, `apply` its base, on a projection class that deletes on an event. */
@DeleteOn(EdgeC::class)
class EdgeBaseApplyProjectedDeletingProjection : SingleStreamProjection<EdgeBaseApplyProjectedDeleting, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun create(e: EdgeDerived): EdgeBaseApplyProjectedDeleting = EdgeBaseApplyProjectedDeleting().also { it.created = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeBaseApplyProjectedDeleting) { doc.baseApplied++ }
}

/** `create` takes the base event, `apply` the derived one, on a self-aggregating type that also has a `shouldDelete`. */
class EdgeBaseCreateEnding {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var derivedApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeDerived) { derivedApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: EdgeBase): EdgeBaseCreateEnding = EdgeBaseCreateEnding().also { it.created = 1 }
    }
}

class EdgeBaseCreateProjected {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var derivedApplied: Int = 0
}

/** `create` takes the base event, `apply` the derived one, on a projection class. */
class EdgeBaseCreateProjectedProjection : SingleStreamProjection<EdgeBaseCreateProjected, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun create(e: EdgeBase): EdgeBaseCreateProjected = EdgeBaseCreateProjected().also { it.created = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeDerived, doc: EdgeBaseCreateProjected) { doc.derivedApplied++ }
}

class EdgeBaseCreateProjectedEnding {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var derivedApplied: Int = 0
}

/** `create` takes the base event, `apply` the derived one, on a projection class that also has a `shouldDelete`. */
class EdgeBaseCreateProjectedEndingProjection : SingleStreamProjection<EdgeBaseCreateProjectedEnding, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun create(e: EdgeBase): EdgeBaseCreateProjectedEnding = EdgeBaseCreateProjectedEnding().also { it.created = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeDerived, doc: EdgeBaseCreateProjectedEnding) { doc.derivedApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true
}

class EdgeBaseCreateProjectedDeleting {
    var id: UUID = UUID(0L, 0L)
    var created: Int = 0
    var derivedApplied: Int = 0
}

/** `create` takes the base event, `apply` the derived one, on a projection class that deletes on an event. */
@DeleteOn(EdgeC::class)
class EdgeBaseCreateProjectedDeletingProjection : SingleStreamProjection<EdgeBaseCreateProjectedDeleting, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun create(e: EdgeBase): EdgeBaseCreateProjectedDeleting = EdgeBaseCreateProjectedDeleting().also { it.created = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeDerived, doc: EdgeBaseCreateProjectedDeleting) { doc.derivedApplied++ }
}

/** `apply` for an interface, declared ahead of the `apply` for a class, on a self-aggregating type that also has a `shouldDelete`. */
class EdgeInterfaceFirstEnding {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker) { markerApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase) { baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true
}

class EdgeInterfaceFirstProjected {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0
}

/** `apply` for an interface, declared ahead of the `apply` for a class, on a projection class. */
class EdgeInterfaceFirstProjectedProjection : SingleStreamProjection<EdgeInterfaceFirstProjected, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker, doc: EdgeInterfaceFirstProjected) { doc.markerApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeInterfaceFirstProjected) { doc.baseApplied++ }
}

class EdgeInterfaceFirstProjectedEnding {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0
}

/** `apply` for an interface, declared ahead of the `apply` for a class, on a projection class that also has a `shouldDelete`. */
class EdgeInterfaceFirstProjectedEndingProjection : SingleStreamProjection<EdgeInterfaceFirstProjectedEnding, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker, doc: EdgeInterfaceFirstProjectedEnding) { doc.markerApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeInterfaceFirstProjectedEnding) { doc.baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true
}

class EdgeInterfaceFirstProjectedDeleting {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0
}

/** `apply` for an interface, declared ahead of the `apply` for a class, on a projection class that deletes on an event. */
@DeleteOn(EdgeC::class)
class EdgeInterfaceFirstProjectedDeletingProjection : SingleStreamProjection<EdgeInterfaceFirstProjectedDeleting, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker, doc: EdgeInterfaceFirstProjectedDeleting) { doc.markerApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeInterfaceFirstProjectedDeleting) { doc.baseApplied++ }
}

/** `apply` for a class, declared ahead of the `apply` for an interface, on a self-aggregating type that also has a `shouldDelete`. */
class EdgeClassFirstEnding {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase) { baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker) { markerApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true
}

class EdgeClassFirstProjected {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0
}

/** `apply` for a class, declared ahead of the `apply` for an interface, on a projection class. */
class EdgeClassFirstProjectedProjection : SingleStreamProjection<EdgeClassFirstProjected, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeClassFirstProjected) { doc.baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker, doc: EdgeClassFirstProjected) { doc.markerApplied++ }
}

class EdgeClassFirstProjectedEnding {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0
}

/** `apply` for a class, declared ahead of the `apply` for an interface, on a projection class that also has a `shouldDelete`. */
class EdgeClassFirstProjectedEndingProjection : SingleStreamProjection<EdgeClassFirstProjectedEnding, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeClassFirstProjectedEnding) { doc.baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker, doc: EdgeClassFirstProjectedEnding) { doc.markerApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: EdgeC): Boolean = true
}

class EdgeClassFirstProjectedDeleting {
    var id: UUID = UUID(0L, 0L)
    var markerApplied: Int = 0
    var baseApplied: Int = 0
}

/** `apply` for a class, declared ahead of the `apply` for an interface, on a projection class that deletes on an event. */
@DeleteOn(EdgeC::class)
class EdgeClassFirstProjectedDeletingProjection : SingleStreamProjection<EdgeClassFirstProjectedDeleting, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeBase, doc: EdgeClassFirstProjectedDeleting) { doc.baseApplied++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EdgeMarker, doc: EdgeClassFirstProjectedDeleting) { doc.markerApplied++ }
}

/** The JVM store's settings for the shape `aggregation-edges`, as `AggregationEdgeShapes` in AggregationEdgeFixtures.cs. */
object AggregationEdgeShapes {
    private val eventTypes: List<Class<*>> = listOf(
        EdgeA::class.java, EdgeB::class.java, EdgeC::class.java, EdgeBase::class.java, EdgeDerived::class.java,
        EdgeMarked::class.java, EdgeDerivedMarked::class.java,
    )

    fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(eventTypes) }
        options.projections { projections ->
            projections.snapshot(EdgeEndsInline::class.java, SnapshotLifecycle.INLINE)
            projections.snapshot(EdgeEndsSoftly::class.java, SnapshotLifecycle.INLINE)
            projections.add(EdgeDeletedLiveProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeDeletedInlineProjection(), ProjectionLifecycle.INLINE)
            projections.add(EdgeEvolvedInlineProjection(), ProjectionLifecycle.INLINE)
            projections.add(EdgeEvolvedLiveProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeBaseApplyProjectedProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeBaseApplyProjectedEndingProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeBaseApplyProjectedDeletingProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeBaseCreateProjectedProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeBaseCreateProjectedEndingProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeBaseCreateProjectedDeletingProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeInterfaceFirstProjectedProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeInterfaceFirstProjectedEndingProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeInterfaceFirstProjectedDeletingProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeClassFirstProjectedProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeClassFirstProjectedEndingProjection(), ProjectionLifecycle.LIVE)
            projections.add(EdgeClassFirstProjectedDeletingProjection(), ProjectionLifecycle.LIVE)
        }
    }
}
