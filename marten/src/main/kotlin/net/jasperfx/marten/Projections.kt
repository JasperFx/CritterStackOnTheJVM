package net.jasperfx.marten

import java.util.function.Consumer
import net.jasperfx.events.EventRegistry
import net.jasperfx.events.daemon.ProjectionErrorAction
import net.jasperfx.marten.events.FlatTables
import net.jasperfx.marten.events.MultiStreamValidation
import net.jasperfx.marten.events.ProjectionSchemaSource
import net.jasperfx.marten.events.SingleStreamSource
import net.jasperfx.projections.AggregateProjection
import net.jasperfx.projections.AsyncOptions
import net.jasperfx.projections.InvalidProjectionException
import net.jasperfx.projections.JasperFxProjection
import net.jasperfx.projections.MultiStreamProjection
import net.jasperfx.projections.ProjectionBase
import net.jasperfx.projections.ProjectionGraph
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSource
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.projections.flattened.FlatTableProjection
import net.jasperfx.weasel.schema.SchemaObject

/**
 * The store's projections: Marten's `StoreOptions.Projections`, on the projection graph every Critter Stack store
 * shares ([ProjectionGraph], #50). Changed through [StoreOptions.Builder.projections], and fixed once the options are
 * built: [add] and [addProjection] on a built store's options are refused.
 *
 * What is registered here:
 * - **a single-stream projection**: a [SingleStreamProjection] with an explicit `evolve`, the path every language
 *   has, or an aggregate with conventional `create` / `apply` methods ([Builder.snapshot]), whose evolver the KSP
 *   processor generated. An aggregate needs no registration to be aggregated live;
 * - **a multi-stream projection** (`net.jasperfx.projections.MultiStreamProjection`): one document from the events of
 *   many streams;
 * - **an event projection** ([net.jasperfx.marten.events.EventProjection]): whatever each event asks for;
 * - **a flat table projection** ([FlatTableProjection]): the values of events in the columns of a table;
 * - **a bare projection** ([JasperFxProjection]), which may be a lambda: handed the events of a save and the session.
 *
 * **Inline** ([ProjectionLifecycle.INLINE], [SnapshotLifecycle.INLINE]): applied in the commit that appends the events,
 * in registration order. The documents a kept projection says it writes are document types of the store whether or not
 * the application registered them. The asynchronous lifecycle is not built.
 *
 * Every projection has a name, unique in the store ([net.jasperfx.projections.DuplicateSubscriptionNamesException]),
 * and a version; a snapshot or a multi-stream document of a version above 1 is kept in a table of its own,
 * `mt_doc_<alias>_<version>`, as in Marten.
 */
class ProjectionOptions private constructor(b: Builder) : ProjectionGraph(EventRegistry(), OTEL_PREFIX) {
    init {
        // Marten 10's choice on top of JasperFx's defaults (marten#6003): a failing identity is parked, not skipped
        errors().applyErrors(ProjectionErrorAction.PARK)
        errors().serializationErrors(ProjectionErrorAction.PARK)
        for (source in b.registered.all()) appendProjectionSource(source)
    }

    /**
     * Every aggregate type a registered projection builds, and no other. Marten's `AllAggregateTypes()` also holds
     * the self-aggregating types it found among the loaded assemblies when the store was built; the JVM store scans
     * nothing, so a type that is only ever aggregated live through its generated evolver is never in this list,
     * before or after its first use.
     */
    val aggregateTypes: Collection<Class<*>> = allAggregateTypes()

    /** The projections that run in the commit of their events, in the order they were registered. */
    val inline: List<ProjectionSource> = java.util.List.copyOf(all().filter { it.lifecycle() == ProjectionLifecycle.INLINE })

    /** What the projections bring to the event store's schema, in the order they were registered. */
    internal fun schemaObjects(flatTables: FlatTables): List<SchemaObject> = all().flatMap { source ->
        when (source) {
            is FlatTableProjection -> flatTables.schemaObjects(source)
            is ProjectionSchemaSource -> source.createSchemaObjects()
            else -> emptyList()
        }
    }

    // Marten's TryFindAggregate takes the first projection of a type; asked by every fetch and aggregation
    private val byAggregate: Map<Class<*>, AggregateProjection> =
        HashMap<Class<*>, AggregateProjection>().also { for (type in aggregateTypes) it[type] = tryFindAggregate(type) }

    /** The projection that builds [aggregateType], or null: `tryFindAggregate`, looked up once. */
    internal fun aggregateFor(aggregateType: Class<*>): AggregateProjection? = byAggregate[aggregateType]

    /** The single-stream projection that builds [aggregateType], or null when there is none or another kind does. */
    internal fun singleStreamFor(aggregateType: Class<*>): SingleStreamSource? = byAggregate[aggregateType] as? SingleStreamSource

    internal fun toBuilder(): Builder = Builder().also { for (source in all()) it.registered.keep(source) }

    override fun onAddProjection(projection: Any) {}

    override fun add(source: ProjectionSource, lifecycle: ProjectionLifecycle, asyncConfiguration: Consumer<AsyncOptions>?) = refuseChange()

    override fun addProjection(
        projection: JasperFxProjection, lifecycle: ProjectionLifecycle, projectionName: String?, asyncConfiguration: Consumer<AsyncOptions>?,
    ) = refuseChange()

    /**
     * JasperFx's validation when the store is built: names, then every projection that validates itself; and Marten's
     * validation of its multi-stream projections, which are JasperFx's own class here and cannot ask for it.
     */
    override fun <T : Any?> assertValidity(options: T) {
        val broken = ArrayList<String>()
        if (options is StoreOptions) for (source in all()) if (source is MultiStreamProjection<*, *>) broken.addAll(MultiStreamValidation.validate(source, options))
        try {
            super.assertValidity(options)
        } catch (e: InvalidProjectionException) {
            throw InvalidProjectionException(e.messages() + broken)
        }
        if (broken.isNotEmpty()) throw InvalidProjectionException(broken)
    }

    private fun refuseChange(): Nothing = throw UnsupportedOperationException(
        "The options of a store are fixed once they are built. Register projections when configuring them: StoreOptions.Builder.projections { … }")

    override fun toString(): String = "ProjectionOptions(${all()})"

    /** The graph the registrations are made in, one at a time, by JasperFx's own rules. */
    internal class Registrations : ProjectionGraph(EventRegistry(), OTEL_PREFIX) {
        override fun onAddProjection(projection: Any) {}

        /** A source that has been through [add] already. */
        fun keep(source: ProjectionSource) = appendProjectionSource(source)
    }

    class Builder internal constructor() {
        internal val registered = Registrations()

        /**
         * Register a single-stream [projection] with [lifecycle]: Marten's `Projections.Add(projection, lifecycle)`.
         * The aggregate type is the projection's first type argument.
         */
        fun add(projection: SingleStreamProjection<*, *, *>, lifecycle: ProjectionLifecycle): Builder = add(projection, lifecycle) {}

        /** [add] with the projection's name, version and options changed by [configure]. */
        fun add(projection: SingleStreamProjection<*, *, *>, lifecycle: ProjectionLifecycle, configure: Consumer<ProjectionBase>): Builder =
            singleStream(SingleStreamSource.aggregateTypeOf(projection), projection, lifecycle, configure)

        /** [add] for a projection whose aggregate type cannot be read from its declaration. */
        fun <T : Any> add(aggregateType: Class<T>, projection: SingleStreamProjection<T, *, *>, lifecycle: ProjectionLifecycle): Builder =
            singleStream(aggregateType, projection, lifecycle) {}

        /**
         * Register a projection that describes itself with [lifecycle]: a multi-stream projection, an event
         * projection, a flat table projection. Marten's `Projections.Add(projection, lifecycle)`.
         */
        fun add(projection: ProjectionSource, lifecycle: ProjectionLifecycle): Builder = add(projection, lifecycle) {}

        /** [add] with the options of the projection's shards changed by [asyncConfiguration]. */
        fun add(projection: ProjectionSource, lifecycle: ProjectionLifecycle, asyncConfiguration: Consumer<AsyncOptions>): Builder {
            assertBuilt(projection.name(), lifecycle)
            registered.add(projection, lifecycle, asyncConfiguration)
            return this
        }

        /**
         * Register a bare [projection], which may be a lambda, under the simple name of its class. A lambda has none
         * worth reading: name it. The session it is handed is a [net.jasperfx.marten.events.ProjectionOperations].
         */
        fun addProjection(projection: JasperFxProjection, lifecycle: ProjectionLifecycle): Builder =
            addProjection(projection, lifecycle, projection.javaClass.simpleName)

        /** [addProjection] under the name [projectionName]. */
        fun addProjection(projection: JasperFxProjection, lifecycle: ProjectionLifecycle, projectionName: String): Builder =
            addProjection(projection, lifecycle, projectionName) {}

        /** [addProjection] with the options of the projection's shard changed by [asyncConfiguration]. */
        fun addProjection(
            projection: JasperFxProjection, lifecycle: ProjectionLifecycle, projectionName: String, asyncConfiguration: Consumer<AsyncOptions>,
        ): Builder {
            assertBuilt(projectionName, lifecycle)
            registered.addProjection(projection, lifecycle, projectionName, asyncConfiguration)
            return this
        }

        /**
         * Name [aggregateType] as an aggregate that is built live from its conventional methods: Marten's
         * `Projections.LiveStreamAggregation<T>()`. Needed only for the store to find the type by its alias; the
         * type is aggregated live without it.
         */
        fun liveStreamAggregation(aggregateType: Class<*>): Builder = singleStream(aggregateType, null, ProjectionLifecycle.LIVE) {}

        /**
         * Keep a snapshot of [aggregateType], an aggregate with conventional `create` / `apply` methods, as a
         * document: Marten's `Projections.Snapshot<T>(lifecycle)`. Its evolver is the one the KSP processor
         * generated. A type with an explicit `evolve` is registered with [add].
         */
        fun snapshot(aggregateType: Class<*>, lifecycle: SnapshotLifecycle): Builder = snapshot(aggregateType, lifecycle) {}

        /** [snapshot] with the projection's name, version and options changed by [configure]. */
        fun snapshot(aggregateType: Class<*>, lifecycle: SnapshotLifecycle, configure: Consumer<ProjectionBase>): Builder = singleStream(
            aggregateType, null, if (lifecycle == SnapshotLifecycle.INLINE) ProjectionLifecycle.INLINE else ProjectionLifecycle.ASYNC, configure)

        private fun singleStream(
            aggregateType: Class<*>, projection: SingleStreamProjection<*, *, *>?, lifecycle: ProjectionLifecycle, configure: Consumer<ProjectionBase>,
        ): Builder {
            // Marten's message for a projection class given to Snapshot<T>()
            require(projection != null || !(ProjectionBase::class.java.isAssignableFrom(aggregateType) || SingleStreamProjection::class.java.isAssignableFrom(aggregateType))) {
                "This registration mechanism can only be used for an aggregate type that is 'self-aggregating'. " +
                    "Please use the projections.add() API instead to register ${aggregateType.name}"
            }
            assertBuilt(aggregateType.name, lifecycle)
            val source = SingleStreamSource(aggregateType, projection)
            configure.accept(source)
            registered.add(source, lifecycle)
            return this
        }

        private fun assertBuilt(described: String, lifecycle: ProjectionLifecycle) = require(lifecycle != ProjectionLifecycle.ASYNC) {
            "The projection $described was registered as $lifecycle: asynchronous projections are not built yet. " +
                "Register it as INLINE, or an aggregate as LIVE"
        }

        internal fun build(): ProjectionOptions = ProjectionOptions(this)
    }

    private companion object {
        /** Marten's prefix of the daemon's metrics. */
        const val OTEL_PREFIX = "marten"
    }
}
