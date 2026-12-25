package net.jasperfx.marten

import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import java.lang.reflect.ParameterizedType

/**
 * One projection of the store: the aggregate type it builds, the projection that applies the events (null for an
 * aggregate with conventional methods, whose evolver the KSP processor generated), and when it runs.
 */
class ProjectionRegistration internal constructor(
    val aggregateType: Class<*>,
    val projection: SingleStreamProjection<*, *, *>?,
    val lifecycle: ProjectionLifecycle,
) {
    override fun toString(): String = "ProjectionRegistration(${aggregateType.name}, ${projection?.javaClass?.name ?: "conventional"}, $lifecycle)"
}

/**
 * The store's projections: Marten's `StoreOptions.Projections`, the part the first event slice has (#8). Changed
 * through [StoreOptions.Builder.projections].
 *
 * An explicit `evolve` is the path every language has: a `SingleStreamProjection` subclass, registered here, needs
 * no annotation processor and no Kotlin. An aggregate with conventional `create` / `apply` methods needs no
 * registration to be aggregated live: its evolver is the one the KSP processor generated.
 */
class ProjectionOptions private constructor(b: Builder) {
    /** The registrations, in the order they were made. */
    val registrations: List<ProjectionRegistration> = java.util.List.copyOf(b.registrations)

    /** Every aggregate type a registration names: what Marten's `AllAggregateTypes()` gives. */
    val aggregateTypes: Collection<Class<*>> = java.util.List.copyOf(LinkedHashSet(registrations.map { it.aggregateType }))

    private val byAggregate: Map<Class<*>, ProjectionRegistration> = registrations.associateBy { it.aggregateType }

    /** The projection registered for [aggregateType], or null: a conventional aggregate, or a type nobody registered. */
    internal fun projectionFor(aggregateType: Class<*>): SingleStreamProjection<*, *, *>? = byAggregate[aggregateType]?.projection

    internal fun toBuilder(): Builder = Builder().also { it.registrations.addAll(registrations) }

    override fun toString(): String = "ProjectionOptions($registrations)"

    class Builder internal constructor() {
        internal val registrations = ArrayList<ProjectionRegistration>()

        /**
         * Register [projection] with [lifecycle]: Marten's `Projections.Add(projection, lifecycle)`. The aggregate
         * type is the projection's first type argument.
         */
        fun add(projection: SingleStreamProjection<*, *, *>, lifecycle: ProjectionLifecycle): Builder =
            register(aggregateTypeOf(projection), projection, lifecycle)

        /** [add] for a projection whose aggregate type cannot be read from its declaration. */
        fun <T : Any> add(aggregateType: Class<T>, projection: SingleStreamProjection<T, *, *>, lifecycle: ProjectionLifecycle): Builder =
            register(aggregateType, projection, lifecycle)

        /**
         * Name [aggregateType] as an aggregate that is built live from its conventional methods: Marten's
         * `Projections.LiveStreamAggregation<T>()`. Needed only for the store to find the type by its alias; the
         * type is aggregated live without it.
         */
        fun liveStreamAggregation(aggregateType: Class<*>): Builder = register(aggregateType, null, ProjectionLifecycle.LIVE)

        private fun register(aggregateType: Class<*>, projection: SingleStreamProjection<*, *, *>?, lifecycle: ProjectionLifecycle): Builder {
            require(lifecycle == ProjectionLifecycle.LIVE) {
                "A projection of ${aggregateType.name} was registered as $lifecycle: only live aggregation is built so far"
            }
            require(registrations.none { it.aggregateType == aggregateType }) { "${aggregateType.name} already has a projection" }
            registrations.add(ProjectionRegistration(aggregateType, projection, lifecycle))
            return this
        }

        internal fun build(): ProjectionOptions = ProjectionOptions(this)

        private fun aggregateTypeOf(projection: SingleStreamProjection<*, *, *>): Class<*> {
            var type: Class<*> = projection.javaClass
            while (type.superclass != SingleStreamProjection::class.java) type = type.superclass
            return when (val argument = (type.genericSuperclass as? ParameterizedType)?.actualTypeArguments?.get(0)) {
                is Class<*> -> argument
                is ParameterizedType -> argument.rawType as Class<*>
                else -> throw IllegalArgumentException(
                    "The aggregate type of ${projection.javaClass.name} cannot be read from its declaration: name it with add(aggregateType, projection, lifecycle)")
            }
        }
    }
}
