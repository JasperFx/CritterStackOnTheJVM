package net.jasperfx.marten.events

import net.jasperfx.events.ShardRole
import net.jasperfx.events.StorageOperations
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.daemon.AggregationScope
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.sessions.SessionProjectionOperations
import net.jasperfx.marten.storage.DocumentIdentity
import net.jasperfx.marten.storage.IdColumnType
import net.jasperfx.projections.AggregateProjection
import net.jasperfx.projections.AsyncShard
import net.jasperfx.projections.InlineProjection
import net.jasperfx.projections.InvalidProjectionException
import net.jasperfx.projections.ProjectionBase
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSource
import net.jasperfx.projections.ProjectionVersion
import net.jasperfx.projections.ShardName
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SubscriptionType
import net.jasperfx.projections.ValidatedProjection
import java.lang.reflect.ParameterizedType

/**
 * A single-stream projection as the store's projection graph holds it (#50): what Marten's
 * `SingleStreamProjection<TDoc, TId>` is by itself, since it is a `ProjectionBase` and an `IProjectionSource`. Here a
 * [SingleStreamProjection] is a class with an `evolve` and nothing else, and an aggregate with conventional methods is
 * its own projection, so the name, the version, the shard and the inline form are this class's.
 *
 * The name is the aggregate type's simple name and the version the one its [ProjectionVersion] says, 1 without one:
 * JasperFx's two rules. Both can be set where the projection is registered.
 */
internal class SingleStreamSource(
    private val aggregateType: Class<*>,
    /** The projection the application wrote, or null for an aggregate with conventional methods. */
    val projection: SingleStreamProjection<*, *, *>?,
) : ProjectionBase(), ProjectionSource, AggregateProjection, ValidatedProjection<StoreOptions> {
    private var applied: AggregateEvolver<Any>? = null

    /** What applies an event to the aggregate. Known once the projection is registered. */
    val evolver: AggregateEvolver<Any> get() = applied ?: build().also { applied = it }

    init {
        name(aggregateType.simpleName)
        // a rebuild clears the snapshots first
        options().deleteViewTypeOnTeardown(aggregateType)
        registerPublishedType(aggregateType)
        aggregateType.getAnnotation(ProjectionVersion::class.java)?.let { version(it.value) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun build(): AggregateEvolver<Any> = AggregateEvolver.of(aggregateType as Class<Any>, projection)

    /**
     * JasperFx's `AssembleAndAssertValidity` for this scope: a projection with nothing to apply an event with is
     * refused where it is registered, not at its first event.
     */
    override fun assembleAndAssertValidity() {
        super.assembleAndAssertValidity()
        if (projection != null) AggregateEvolver.assertAppliesEvents(projection)
        val evolver = try {
            evolver
        } catch (e: IllegalArgumentException) {
            throw InvalidProjectionException(e.message ?: "${aggregateType.name} applies no events").also { it.initCause(e) }
        }
        for (type in evolver.handledEventTypes()) if (type !in includedEventTypes()) includeType(type)
    }

    // ---- what the projection is

    override fun aggregateType(): Class<*> = aggregateType

    /** The stream identity type the projection names, else the aggregate's id type; `Object` for an aggregate with no id. */
    override fun identityType(): Class<*> {
        var type: Class<*>? = projection?.javaClass
        while (type != null && type != Any::class.java) {
            val generic = type.genericSuperclass
            if (generic is ParameterizedType && generic.rawType == SingleStreamProjection::class.java) {
                (generic.actualTypeArguments[1] as? Class<*>)?.let { return it }
                break
            }
            type = type.superclass
        }
        return if (DocumentIdentity.hasIdMember(aggregateType)) DocumentIdentity.resolve(aggregateType, null).declaredType else Any::class.java
    }

    override fun overwriteVersion(version: Int) = super<ProjectionBase>.overwriteVersion(version)
    override fun scope(): AggregationScope = AggregationScope.SINGLE_STREAM
    override fun type(): SubscriptionType = SubscriptionType.SINGLE_STREAM_PROJECTION
    override fun allEventTypes(): List<Class<*>> = java.util.List.copyOf(evolver.handledEventTypes())
    override fun implementationType(): Class<*> = projection?.javaClass ?: aggregateType
    override fun shardNames(): List<ShardName> = listOf(ShardName.compose(name(), version()))
    override fun shards(): List<AsyncShard> = listOf(AsyncShard(options(), ShardRole.PROJECTION, ShardName.compose(name(), version()), this, this))

    /**
     * The snapshots of a save. The store does not call this for a projection of its own graph: it reads the stored
     * snapshots of every single-stream projection that stands next to another in one round trip.
     */
    override fun buildForInline(): InlineProjection = InlineProjection { operations: StorageOperations, streams: List<StreamAction> ->
        (operations as SessionProjectionOperations).applySnapshots(this, streams)
    }

    // ---- validation: Marten's SingleStreamProjection.ValidateConfiguration

    override fun optionsType(): Class<StoreOptions> = StoreOptions::class.java

    override fun validateConfiguration(options: StoreOptions): List<String> {
        // An aggregate that is only built live has no document, and Marten 10.7.0 validates one all the same. Here the
        // identity of a live aggregate is optional (#46), so there is nothing to compare.
        if (lifecycle() == ProjectionLifecycle.LIVE) return emptyList()
        val mapping = options.documentMappings.first { it.documentType == aggregateType }
        val guid = options.events.streamIdentity == StreamIdentity.AS_GUID
        val streamId = if (guid) "UUID" else "String"
        val broken = ArrayList<String>(2)
        // a type that wraps the stream's kind of id is the stream's kind, as in Marten
        if (mapping.identity.columnType != (if (guid) IdColumnType.UUID else IdColumnType.STRING)) broken.add(
            "Id type mismatch. The stream identity type is $streamId (or a strong typed identifier type that is convertible to $streamId), " +
                "but the aggregate document ${mapping.documentType.name} id type is ${mapping.idType.simpleName}")
        if (mapping.tenancyStyle != options.events.tenancyStyle) broken.add(
            "Tenancy storage style mismatch between the events (${options.events.tenancyStyle}) and the aggregate type " +
                "${mapping.documentType.name} (${mapping.tenancyStyle})")
        // Marten's third check (a soft-deleted aggregate built by conventional methods) is of its reflection path only:
        // an aggregate whose evolver was generated passes it (measured on 10.7.0, #46), and every conventional
        // aggregate here has a generated evolver.
        return broken
    }

    override fun toString(): String =
        "SingleStreamProjection(${aggregateType.name}${if (projection == null) "" else ", ${projection.javaClass.name}"}, ${lifecycle()})"

    companion object {
        /** The aggregate type of [projection], read from its declaration. */
        fun aggregateTypeOf(projection: SingleStreamProjection<*, *, *>): Class<*> {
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
