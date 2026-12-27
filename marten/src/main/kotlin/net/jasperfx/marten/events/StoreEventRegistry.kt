package net.jasperfx.marten.events

import net.jasperfx.events.Event
import net.jasperfx.events.EventRegistry
import net.jasperfx.events.EventTypeNames
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.tags.EventTagRule
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.events.tags.TagValueCodec
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.schema.EventTagTables
import net.jasperfx.marten.storage.DocumentIdentity
import net.jasperfx.marten.storage.IdColumnType
import net.jasperfx.projections.AggregateProjection
import net.jasperfx.projections.EventFilterable
import net.jasperfx.projections.ProjectionWrapping
import net.jasperfx.weasel.Identifier
import java.lang.reflect.Modifier
import java.util.function.Function

/**
 * The tag types and rules of a store that is being configured, with JasperFx's rules for registering them and
 * Marten's own: a tag wraps a value a tag table has a column for, or it is refused at the call.
 */
internal class ConfiguredTagTypes : EventRegistry() {
    override fun addTagType(registration: TagTypeRegistration): TagTypeRegistration {
        require(TagValueCodec.isSupportedValueType(registration.simpleType())) { EventTagTables.unsupported(registration) }
        // the key of a version per event type is `suffix:event type` (mt_dcb_tag_version.tag_table)
        require(':' !in registration.tableSuffix()) { "The table suffix '${registration.tableSuffix()}' of the tag type ${registration.tagType().name} cannot contain a colon" }
        return super.addTagType(registration)
    }

    fun keep(registration: TagTypeRegistration) { addTagType(registration) }
    fun keep(rule: EventTagRule) = addTagRule(rule)
}

/**
 * The store's event registry: Marten's `EventGraph` as JasperFx's `EventRegistry` sees it, complete when it is built:
 * the registered event types, the ones the projections read, the tag types registered and found (#51), and the declared
 * stream id types. The schema is built from its tag types, so it comes before the store's database.
 *
 * The append mode is the store's: Marten's default, `QuickWithServerTimestamps`, where the timestamps come from the
 * store's clock, or `Quick`.
 */
internal class StoreEventRegistry(private val store: StoreOptions) : EventRegistry() {
    /** The declared stream id types (`events.streamIdType`), each with the read that unwraps it by the document id rule. */
    val streamIdTypes: Map<Class<*>, (Any) -> Any?> = declaredStreamIdTypes()

    private var discovering = false

    init {
        val options = store.events
        streamIdentity(options.streamIdentity)
        appendMode(options.appendMode)
        clock(options.clock)
        // Marten names a type where it is added: each registered type under the style of its own call
        for (type in options.eventTypes) {
            namingStyle(options.eventTypeNamingStyles[type] ?: options.namingStyle)
            addEventType(type)
        }
        namingStyle(options.namingStyle)
        for ((type, alias) in options.eventTypeAliases) mapEventType(type, alias)

        val projections = store.projections.all()
        // JasperFx's AssertValidity: the events a projection says it reads are event types of the store, so an event
        // it wrote in another process is read as its class
        for (source in projections) {
            if (source !is EventFilterable) continue
            for (type in source.includedEventTypes()) {
                // an interface or an abstract class a handler takes is no event's class; a sealed one names them
                if (!type.isSealed && (type.isInterface || Modifier.isAbstract(type.modifiers))) continue
                addEventType(type)
            }
        }
        for (type in streamIdTypes.keys) require(!isEventTypeRegistered(type)) {
            "${type.name} is declared as a stream id type (events.streamIdType) and registered as an event type: it is one or the other"
        }

        for (registration in options.tagTypes) addTagType(registration.copy())
        for (rule in options.tagRules) addTagRule(rule)
        autoDiscoverTagTypes(options.autoDiscoverTagTypes)
        discovering = true
        discoverTagTypesFrom(projections.map(::forDiscovery)) { message, cause -> LOG.log(System.Logger.Level.WARNING, message, cause) }
        discovering = false
        val problems = validateStreamIdentityTags()
        require(problems.isEmpty()) { problems.joinToString("\n") }
    }

    /**
     * What discovery reads of [projection]. An aggregate whose id the store has no column for has no identity to read:
     * it is built live and left as its fold made it (#46), and only its event types count.
     */
    private fun forDiscovery(projection: Any): Any {
        val inner = if (projection is ProjectionWrapping) projection.innerProjection() else projection
        if (inner !is AggregateProjection) return inner
        return try {
            inner.identityType()
            inner
        } catch (_: InvalidDocumentException) {
            EventFilterable().also { it.includedEventTypes().addAll(inner.allEventTypes()) }
        }
    }

    /**
     * Two tag types of one suffix would share a table and a parameter, and a table name has 63 bytes. A type somebody
     * registered is refused for either; one the store found by itself is passed over with a warning, because an
     * application should not fail to start over a tag it may never use (marten#5649).
     */
    override fun addTagType(registration: TagTypeRegistration): TagTypeRegistration {
        val same = tagTypes().firstOrNull { it.tagType() != registration.tagType() && it.tableSuffix() == registration.tableSuffix() }
        val problem = when {
            same != null -> "The tag types ${same.tagType().name} and ${registration.tagType().name} would share the table suffix " +
                "'${registration.tableSuffix()}'. Register one of them with another: ${TagTypeRegistration.registrationLine(registration.tagType(), registration.tableSuffix() + "_2", null)}"
            else -> try {
                EventTagTables.tableName(Identifier.of(store.events.databaseSchemaName), registration)
                null
            } catch (e: IllegalArgumentException) {
                "The table of the tag type ${registration.tagType().name} has no usable name: ${e.message}. Register it with another table suffix"
            }
        }
        if (problem == null) return super.addTagType(registration)
        require(discovering) { problem }
        LOG.log(System.Logger.Level.WARNING, "Not registering a tag type the store found by itself. $problem")
        return same ?: registration.copy()
    }

    /** Marten's `EventGraph.BuildEvent`: an event the application wrapped itself keeps its own id, time and metadata. */
    override fun buildEvent(eventData: Any): Event<*> {
        assertNotAStreamId(if (eventData is Event<*>) eventData.data() else eventData)
        if (eventData !is Event<*>) return super.buildEvent(eventData)
        val data = eventData.data()
        if (data != null) assertEventData(data)
        val mapping = eventMappingFor(eventData.eventType())
        eventData.eventTypeName(mapping.eventTypeName())
        eventData.javaTypeName(mapping.javaTypeName())
        if (data != null) applyEventTags(eventData)
        return eventData
    }

    /** A value of a declared stream id type is never an event: it is the id, in the place of an event. */
    private fun assertNotAStreamId(data: Any?) {
        if (data == null || data.javaClass !in streamIdTypes) return
        throw IllegalArgumentException(
            "A ${data.javaClass.typeName} cannot be appended as an event: it is a stream id type of this store " +
                "(events.streamIdType). The stream id comes first in the call, and the events follow it.",
        )
    }

    /** Each declared stream id type with its unwrapping read; a type that cannot name this store's streams is refused. */
    private fun declaredStreamIdTypes(): Map<Class<*>, (Any) -> Any?> {
        val isGuid = store.events.streamIdentity == StreamIdentity.AS_GUID
        val declared = LinkedHashMap<Class<*>, (Any) -> Any?>()
        for (type in store.events.streamIdTypes) {
            val (kind, unwrap) = DocumentIdentity.wrapperOf(type) ?: throw IllegalArgumentException(
                "${type.name} cannot be a stream id type (events.streamIdType): a stream id type wraps exactly one UUID or one " +
                    "String (a record with one component, or a class with one field)",
            )
            if (isGuid) require(kind == IdColumnType.UUID) {
                "${type.name} cannot be a stream id type of this event store, which names its streams by a UUID " +
                    "(events.streamIdentity = AS_GUID): what it wraps is a ${kind.sqlType} column's value. Declare a type that wraps a UUID, or set " +
                    "events.streamIdentity to AS_STRING"
            } else require(kind == IdColumnType.STRING) {
                "${type.name} cannot be a stream id type of this event store, which names its streams by a string " +
                    "(events.streamIdentity = AS_STRING): what it wraps is a ${kind.sqlType} column's value. Declare a type that wraps a String, or set " +
                    "events.streamIdentity to AS_GUID"
            }
            declared[type] = unwrap
        }
        return java.util.Collections.unmodifiableMap(declared)
    }

    /** Marten's `EventGraph.AliasFor`: the class's short name as a table alias (`InteropTrip` is `interop_trip`). */
    override fun aliasFor(aggregateType: Class<*>): String = EventTypeNames.toTableAlias(aggregateType.simpleName)

    /** Marten's `EventGraph.FindAggregateType`: the registered aggregate type of that alias, whatever its case. */
    override fun findAggregateType(aggregateTypeName: String): Class<*>? =
        store.projections.aggregateTypes.firstOrNull { aggregateTypeName.equals(aggregateAliasFor(it), ignoreCase = true) }

    private companion object {
        private val LOG: System.Logger = System.getLogger("net.jasperfx.marten.events")
    }
}
