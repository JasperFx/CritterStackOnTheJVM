package net.jasperfx.interop

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.StoreOptions
import net.jasperfx.projections.SnapshotLifecycle
import java.util.UUID

// The JVM twins of AggregationInteropFixtures.cs (#46), under the same simple names: the aggregates both runtimes
// fold and store over one another's streams. The events are EdgeA, EdgeB and EdgeC; each aggregate starts on an A,
// counts the Bs and ends on a C. For Guid streams the live one is EdgeEndsLive and the inline one EdgeEndsInline.

/**
 * An aggregate's id of the application's own type, around the stream's Guid. A class with one member, so the
 * stored JSON is what System.Text.Json writes for the .NET record struct: `{"value": …}`.
 */
data class EdgeTypedId(val value: UUID)

/** An inline snapshot whose id wraps the stream's id. */
class EdgeTypedInline {
    var id: EdgeTypedId? = null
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
        fun create(e: EdgeA): EdgeTypedInline = EdgeTypedInline().also { it.starts = 1 }
    }
}

/** `EdgeEndsLive` for a store whose streams are named by a string. */
class EdgeKeyedLive {
    var id: String = ""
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
        fun create(e: EdgeA): EdgeKeyedLive = EdgeKeyedLive().also { it.starts = 1 }
    }
}

/** `EdgeEndsInline` for a store whose streams are named by a string. */
class EdgeKeyedInline {
    var id: String = ""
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
        fun create(e: EdgeA): EdgeKeyedInline = EdgeKeyedInline().also { it.starts = 1 }
    }
}

/** An aggregate's id of the application's own type, around the stream's key. */
data class EdgeKeyedTypedId(val value: String)

/** An inline snapshot whose id wraps the stream's key. */
class EdgeKeyedTypedInline {
    var id: EdgeKeyedTypedId? = null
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
        fun create(e: EdgeA): EdgeKeyedTypedInline = EdgeKeyedTypedInline().also { it.starts = 1 }
    }
}

/** The JVM store's settings for the shapes `aggregation-interop…`, as `AggregationInteropShapes` in the console. */
object AggregationInteropShapes {
    const val GUIDS = "aggregation-interop"
    const val GUIDS_QUICK = "aggregation-interop-quick"
    const val KEYS = "aggregation-interop-string"
    const val KEYS_QUICK = "aggregation-interop-string-quick"

    /**
     * [GUIDS] on the .NET side with `Events.AutoDiscoverTagTypes` left on, Marten's default: the JVM store's settings
     * are those of [GUIDS], and the test records what Marten's schema has more.
     */
    const val GUIDS_DISCOVERED_TAGS = "aggregation-interop-discovered-tags"

    /** The shapes both runtimes hold the same schema for. */
    val names: List<String> = listOf(GUIDS, GUIDS_QUICK, KEYS, KEYS_QUICK)

    fun keyed(shape: String): Boolean = shape == KEYS || shape == KEYS_QUICK

    fun quick(shape: String): Boolean = shape == GUIDS_QUICK || shape == KEYS_QUICK

    /**
     * As `AggregationInteropShapes` in the console, which also turns `Events.AutoDiscoverTagTypes` off: the JVM
     * store has no tag tables, and Marten makes one for a strong-typed aggregate id unless told not to.
     */
    fun configure(shape: String, options: StoreOptions.Builder) {
        options.events { events ->
            events.addEventTypes(listOf(EdgeA::class.java, EdgeB::class.java, EdgeC::class.java))
            if (keyed(shape)) events.streamIdentity(StreamIdentity.AS_STRING)
            if (quick(shape)) events.appendMode(EventAppendMode.QUICK)
        }
        options.projections { projections ->
            if (keyed(shape)) {
                projections.snapshot(EdgeKeyedInline::class.java, SnapshotLifecycle.INLINE)
                projections.snapshot(EdgeKeyedTypedInline::class.java, SnapshotLifecycle.INLINE)
            } else {
                projections.snapshot(EdgeEndsInline::class.java, SnapshotLifecycle.INLINE)
                projections.snapshot(EdgeTypedInline::class.java, SnapshotLifecycle.INLINE)
            }
        }
    }
}
