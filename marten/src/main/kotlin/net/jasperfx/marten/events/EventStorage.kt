package net.jasperfx.marten.events

import net.jasperfx.events.Event
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.EventQueryFilter
import net.jasperfx.events.EventRegistry
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.EventTypeNames
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.PagedEvents
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamActionType
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.StreamState
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.ArchivedStreamException
import net.jasperfx.events.EventDeserializationFailureException
import net.jasperfx.events.UnknownEventTypeException
import net.jasperfx.events.tags.DcbTagMembers
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.internal.ClassLookup
import net.jasperfx.marten.EventMetadataOptions
import net.jasperfx.marten.EventStoreOptions
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.Version
import net.jasperfx.marten.events.schema.EventFunctions
import net.jasperfx.marten.events.schema.EventTables
import net.jasperfx.marten.storage.DocumentIdentity
import net.jasperfx.marten.storage.DocumentMember
import net.jasperfx.marten.storage.DocumentMembers
import net.jasperfx.marten.storage.IdColumnType
import net.jasperfx.marten.storage.MartenDatabase
import net.jasperfx.marten.storage.NpgsqlMoments
import net.jasperfx.projections.EventFilterable
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.PgArrays
import net.jasperfx.weasel.PooledStringArray
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.SqlStates
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.lang.reflect.Modifier
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.EnumSet
import java.util.UUID

/** An operation of the event store: `saveChanges()` writes these before any document operation, as Marten does. */
internal interface EventOperation

/**
 * The event store of one `DocumentStore`: its registry, the names of its schema objects, and what a session writes
 * and reads with them (#8). One per store, with no state beyond lookups that are written once per type.
 *
 * **The append is Marten 10.7.0's:** one call of the store's own `mt_quick_append_events` per stream, for a start
 * and for an append alike, with the parameters in Marten's order and the values Marten binds. See [AppendEvents].
 * Under the `Quick` mode a start is the stream's row and one insert per event instead ([InsertStream],
 * [InsertEvent]), as Marten routes it.
 */
internal class EventStorage(
    private val options: StoreOptions,
    val serializer: StoreSerializer,
    private val database: MartenDatabase,
    val registry: StoreEventRegistry,
) {
    val settings: EventStoreOptions = options.events
    val isGuid: Boolean = settings.streamIdentity == StreamIdentity.AS_GUID

    val conjoined: Boolean = settings.tenancyStyle == TenancyStyle.CONJOINED

    /** The function takes the events' timestamps (`QuickWithServerTimestamps`); under `Quick` it stamps `now()`. */
    val sendsTimestamps: Boolean = settings.appendMode == EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS

    /**
     * Marten's `startNeedsDedicatedStreamInsert` (`QuickEventAppender`): under `Quick` a start writes the stream's
     * row and its events itself, where every other save goes through the function.
     */
    val startsInsertTheStream: Boolean = settings.appendMode == EventAppendMode.QUICK

    /** Marten's `UseExclusiveLockOnConcurrentAppends`: the lock a save takes on a stream's row. */
    val exclusiveStreamLock: Boolean = settings.useExclusiveLockOnConcurrentAppends
    val metadata: EventMetadataOptions = settings.metadata

    private val schema: Identifier = Identifier.of(settings.databaseSchemaName)
    val appendFunction: DbObjectName = EventTables.name(schema, EventFunctions.QUICK_APPEND)
    val streamsTable: DbObjectName = EventTables.name(schema, EventTables.STREAMS)
    val eventsTable: DbObjectName = EventTables.name(schema, EventTables.EVENTS)
    val eventsSequence: DbObjectName = EventTables.name(schema, EventTables.EVENT_SEQUENCE)

    /**
     * The id of this store's tombstone stream under Guid stream ids (#43): one per store, picked when the store is
     * built, as JasperFx's `Tombstone.StreamId` is one per .NET process. Under string keys the stream is
     * `Tombstone.STREAM_KEY`, for every store.
     */
    val tombstoneStreamId: UUID = UUID.randomUUID()

    // How the events of a type are applied, by aggregate type. Written once per type, at its first aggregation; read
    // on every aggregation. Per store: two stores may register different projections for one type.
    private val evolvers = ClassLookup<AggregateEvolver<*>>()

    // The id of a live aggregate, by aggregate type (a DocumentIdentity); NO_IDENTITY for a type with none.
    private val identities = ClassLookup<Any>()

    // The member a live aggregate's version is written to, by aggregate type; NO_MEMBER for a type with none.
    private val versions = ClassLookup<DocumentMember>()

    val dcbConflictScope: DcbConflictScope = settings.dcbConflictScope

    /** What a save writes for the tags of its events (#51), or null for a store with no tag type. */
    val tags: EventTagStorage? = registry.tagTypes().takeIf { it.isNotEmpty() }?.let { EventTagStorage(this, schema, it) }

    /** The event tables and functions exist before the first statement that uses them: Marten's `EnsureStorageExists(typeof(IEvent))`. */
    fun ensureStorage() = database.ensureStorage(EventEnvelope::class.java)

    // ---- guards (Marten's EventOperationsBase.assertStream) ----

    fun assertGuidIdentity() = check(isGuid) {
        "This event store names its streams by a string (events.streamIdentity = AS_STRING): use the calls that take a " +
            "stream key, or set events.streamIdentity to AS_GUID"
    }

    fun assertStringIdentity() = check(!isGuid) {
        "This event store names its streams by a UUID (events.streamIdentity = AS_GUID): use the calls that take a " +
            "UUID stream id, or set events.streamIdentity to AS_STRING"
    }

    fun assertStreamId(id: UUID) =
        require(id.mostSignificantBits != 0L || id.leastSignificantBits != 0L) { "Cannot use an empty UUID as the stream id" }

    fun assertStreamKey(key: String) = require(key.isNotEmpty()) { "The stream key cannot be empty" }

    /**
     * The `UUID` or the `String` that [streamId] stands for: itself, or the value a declared stream id type wraps
     * (`events.streamIdType`). Any other argument is refused, by its type and never by its value: where a stream id
     * is expected, a value of a type nobody declared is most often the first event of a call that left the id out.
     */
    fun streamIdOf(streamId: Any): Any = streamIdOf(streamId, reading = false)

    /**
     * [streamIdOf] for a read (#44): the same values are taken and the same refused, and the refusal says what a
     * read is given, where a write's says that the id is probably missing ahead of the events.
     */
    fun readStreamIdOf(streamId: Any): Any = streamIdOf(streamId, reading = true)

    /**
     * [readStreamIdOf] where the aggregate is named beside the stream, as every fetch names it (#48): the
     * aggregate's own id is taken too, declared or not, because an aggregate's id is its stream's. Marten's
     * `FetchForWriting<T, TId>(TId)`.
     */
    fun aggregateStreamIdOf(type: Class<*>, streamId: Any): Any =
        if (streamId is UUID || streamId is String) streamId
        else identityOf(type)?.toStream(streamId) ?: streamIdOf(streamId, reading = true)

    private fun streamIdOf(streamId: Any, reading: Boolean): Any {
        if (streamId is UUID || streamId is String) return streamId
        val type = streamId.javaClass
        val unwrap = registry.streamIdTypes[type] ?: throw IllegalArgumentException(
            if (reading) {
                "A ${type.typeName} was given where the stream id is expected. A stream is read by its UUID or its String key, " +
                    "or by a value of a declared stream id type. If ${type.typeName} is the type of a stream id, declare it " +
                    "where the store is configured, with events.streamIdType(...)"
            } else {
                "A ${type.typeName} was given where the stream id is expected. The stream id is probably missing from this call: " +
                    "it comes first, and the events follow it. If ${type.typeName} is the type of a stream id, declare it " +
                    "where the store is configured, with events.streamIdType(...)"
            },
        )
        return unwrap(streamId) ?: throw IllegalArgumentException("The ${type.typeName} given as the stream id wraps null")
    }

    /** Marten's `assertStreamTypeDeclared`: under `useMandatoryStreamTypeDeclaration` a start names its stream type. */
    fun assertStreamTypeDeclared(aggregateType: Class<*>?) {
        if (aggregateType == null && settings.useMandatoryStreamTypeDeclaration) throw StreamTypeMissingException()
    }

    // ---- writing ----

    /**
     * The statements that write a prepared [stream]'s events ([StreamAction.prepareEvents] has run), added to
     * [unitOfWork]: Marten's routing in
     * `QuickEventAppender.registerOperationsForStreams`. A start under the `Quick` mode is the stream's row and
     * then one insert per event, each returning its sequence; everything else is one call of the function.
     */
    fun addAppendOperations(stream: StreamAction, unitOfWork: UnitOfWork, tagWrites: EventTagWrites?) {
        if (startsInsertTheStream && stream.actionType() == StreamActionType.START) {
            unitOfWork.add(InsertStream(this, stream))
            for (event in stream.events()) unitOfWork.add(InsertEvent(this, stream, event))
            tagWrites?.add(stream, null)
        } else {
            val append = AppendEvents(this, stream, unitOfWork)
            unitOfWork.add(append)
            tagWrites?.add(stream, append)
        }
    }

    /**
     * Marten's `LockStreamsForAppend.QueueIfManyStreams` (marten#6083): when a save appends to more than one stream,
     * the rows of all of them are locked first, in one statement and one order, so two sessions appending to the same
     * streams in opposite orders wait for each other and neither deadlocks. Null when at most one stream is written.
     */
    fun lockOperation(streams: List<StreamAction>, unitOfWork: UnitOfWork): StorageOperation? {
        if (streams.size < 2) return null
        val distinct = ArrayList<StreamAction>(streams.size)
        for (stream in streams) {
            val known = distinct.any { identityOf(it) == identityOf(stream) && (!conjoined || it.tenantId() == stream.tenantId()) }
            if (!known) distinct.add(stream)
        }
        return if (distinct.size < 2) null else LockStreamsForAppend(this, distinct, unitOfWork)
    }

    fun identityOf(stream: StreamAction): Any = if (isGuid) stream.id() else stream.key()

    /** Whether the detail of a refused key names the tenant of [stream], first among its values; always, where keys have no tenant. */
    fun namesTenantOf(stream: StreamAction, sem: ServerErrorMessage): Boolean =
        !conjoined || sem.detail?.contains("(${stream.tenantId()}, ") == true

    /**
     * Marten's `AssertStreamVersion`, for a stream handle that asked for its version to be checked and appended
     * nothing (`alwaysEnforceConsistency`): the save reads the stream's version and fails when it has moved.
     */
    fun assertVersionOperation(stream: StreamAction): StorageOperation {
        // Marten hands the operation out from the session's event storage, which exists by then
        ensureStorage()
        return AssertStreamVersion(this, stream)
    }

    /**
     * An event's timestamp as `mt_quick_append_events` takes it: cut to microseconds as Npgsql cuts a
     * `DateTimeOffset`, in UTC. Only what a .NET `DateTimeOffset` holds is taken, since .NET reads the row too.
     */
    fun timestampText(timestamp: Instant): String {
        val utc = timestamp.atOffset(ZoneOffset.UTC)
        val sent = (if (utc.year in 1..9999) NpgsqlMoments.timestampTz(utc) else null)
            ?: throw IllegalArgumentException("An event's timestamp of $timestamp is outside the years 1 to 9999, which is what the events table holds for both runtimes")
        return when (sent) {
            OffsetDateTime.MIN -> "-infinity"
            OffsetDateTime.MAX -> "infinity"
            else -> TIMESTAMP.format(sent)
        }
    }

    // ---- reading ----

    /**
     * The events of one stream in the order they were appended, archived and skipped ones left out, within the
     * bounds Marten's `FetchStreamAsync` takes: up to [version], stamped no later than [timestamp], from
     * [fromVersion]. 0 and null are no bound.
     */
    fun streamEvents(
        id: UUID?,
        key: String?,
        tenantId: String,
        version: Long = 0,
        timestamp: Instant? = null,
        fromVersion: Long = 0,
    ): QueryHandler<List<Event<*>>> = StreamEvents(this, id, key, tenantId, version, timestamp?.let(::timestampBound), fromVersion)

    /** The stream's row as its state, or null: Marten's `FetchStreamStateAsync`. */
    fun streamState(id: UUID?, key: String?, tenantId: String): QueryHandler<StreamState> = StreamStateRead(this, id, key, tenantId)

    /**
     * The event of that id, or null: Marten's `LoadAsync(Guid)`. Under conjoined tenancy only an event of
     * [tenantId], the session's tenant (#47).
     */
    fun singleEvent(eventId: UUID, tenantId: String): QueryHandler<Event<*>> = SingleEvent(this, eventId, tenantId)

    /**
     * The filters of an [EventQuery] this store honors: every one, less each metadata filter whose column the store
     * does not write (Marten's `QueryEventsAsync`, which subtracts the same three). A query that supplies one of
     * those is refused by name and never answered unfiltered.
     */
    val supportedQueryFilters: Set<EventQueryFilter> = run {
        val filters = EnumSet.allOf(EventQueryFilter::class.java)
        if (!metadata.correlationIdEnabled) filters.remove(EventQueryFilter.CORRELATION_ID)
        if (!metadata.causationIdEnabled) filters.remove(EventQueryFilter.CAUSATION_ID)
        if (!metadata.userNameEnabled) filters.remove(EventQueryFilter.USER_NAME)
        Collections.unmodifiableSet(filters)
    }

    /** The registered tag type, or a refusal that says how to register it. */
    fun tagTypeOf(tagType: Class<*>): EventTagType = tags?.ordinalOf(tagType)?.takeIf { it >= 0 }?.let { tags.types[it] }
        ?: throw IllegalStateException(
            "Tag type ${tagType.name} is not registered. Call events.registerTagType(${tagType.simpleName}.class) first.")

    /** The events a tag query selects: Marten's `QueryByTagsAsync`. */
    fun eventsByTags(query: EventTagQuery, tenantId: String, includeTags: Boolean): QueryHandler<List<Event<*>>> =
        EventsByTags(this, TagConditions(this, query), tenantId, includeTags)

    /** Whether a tag query selects an event: Marten's `EventsExistAsync`. */
    fun eventsExist(query: EventTagQuery, tenantId: String): QueryHandler<Boolean> = TaggedEventsExist(this, TagConditions(this, query), tenantId)

    /** The where clause of every read by tags, over `mt_events as d`: archived and skipped events are left out. */
    fun appendTaggedEvents(builder: CommandBuilder, conditions: TagConditions, tenantId: String): CommandBuilder {
        conditions.appendTo(builder, "d", tenantId)
        if (conjoined) builder.append(" and d.tenant_id = ").appendParameter(tenantId)
        return builder.append(" and d.is_archived = FALSE and d.is_skipped = FALSE")
    }

    /** [appendTaggedEvents] of a boundary: only the events its aggregate reads. The fetch selects them, and a save may count them again. */
    fun appendBoundaryEvents(builder: CommandBuilder, boundary: BoundaryRead): CommandBuilder {
        appendTaggedEvents(builder, boundary.conditions, boundary.tenantId)
        val names = boundary.eventTypeNames ?: return builder
        return builder.append(" and d.type = any(").appendParameter(names).append("::varchar[])")
    }

    /** What `fetchForWritingByTags` is about to read for an aggregate of [type]: Marten's `FetchForWritingByTagsHandler`. */
    fun boundary(type: Class<*>, query: EventTagQuery, tenantId: String): BoundaryRead =
        BoundaryRead(TagConditions(this, query), tenantId, eventTypeNamesReadBy(type))

    /**
     * The names under which the events an aggregate of [type] handles are stored, or null when it handles every event
     * or one it knows by a base class or an interface alone: Marten's `resolveAggregatorEventTypeNames`.
     */
    private fun eventTypeNamesReadBy(type: Class<*>): Array<String?>? {
        val handled = evolverFor(type).handledEventTypes()
        if (handled.isEmpty() || handled.any { it == Any::class.java || it.isInterface || Modifier.isAbstract(it.modifiers) }) return null
        return handled.map { registry.eventMappingFor(it).eventTypeName() }.distinct().toTypedArray()
    }

    /** One page of the events [query] matches, with the number it matches: Marten's `QueryEventsAsync`. */
    fun eventQuery(query: EventQuery, tenantId: String): EventQueryRead = EventQueryRead(this, query, tenantId)

    /**
     * A time to compare the `timestamp` column with, as text for `?::timestamptz`: cut to microseconds as Npgsql
     * cuts the `DateTimeOffset` it binds, so that the bound and the stored time are compared at the precision the
     * column has. A bound before the year 1 or after the year 9999, which no event of either runtime is stamped
     * with, is the column's own extreme.
     */
    fun timestampBound(bound: Instant): String {
        // by the seconds, since an Instant reaches years no OffsetDateTime holds
        if (bound.epochSecond < FIRST_SECOND_OF_YEAR_1) return "-infinity"
        if (bound.epochSecond >= FIRST_SECOND_OF_YEAR_10000) return "infinity"
        return timestampText(bound)
    }

    /**
     * Marten's `LoadAsync<T>` adds `T` to the event types before it reads, so that a row another process wrote
     * under the type's alias is read as a `T`. Only a class an event can be an instance of is registered: a
     * supertype asked for (an interface, an abstract class) names no alias.
     */
    fun registerLoadedType(eventType: Class<*>) {
        val abstractType = eventType.isInterface || Modifier.isAbstract(eventType.modifiers)
        if (eventType == Any::class.java || (abstractType && !eventType.isSealed)) return
        // a sealed family registers what it permits, as at an append
        registry.addEventType(eventType)
    }

    /**
     * [event] as an event of [eventType], or a `ClassCastException` that names both types: Marten's
     * `As<IEvent<T>>()`, which fails with `InvalidCastException`. Never null: the caller asked for an event by
     * its id and named its type, and a different type is a mistake to hear about.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> typed(eventType: Class<T>, event: Event<*>): Event<T> {
        val data = event.data()
        if (!eventType.isInstance(data)) {
            throw ClassCastException(
                "The event with the id " + event.id() + " is a " + data?.javaClass?.name + " (event type " + event.eventTypeName() +
                    "), and cannot be read as a " + eventType.name,
            )
        }
        return event as Event<T>
    }

    /** `select <the event columns> from mt_events as d`, the select every read of whole events starts with. */
    fun appendEventSelect(builder: CommandBuilder): CommandBuilder =
        appendEventColumns(builder.append("select ")).append(" from ").appendIdentifier(eventsTable).append(" as d")

    /** The [EVENT_COLUMN_COUNT] columns [readEvent] reads, from `mt_events as d`. */
    fun appendEventColumns(builder: CommandBuilder): CommandBuilder =
        builder.append(
            "d.id, d.type, d.version, d.data, d.seq_id, d.stream_id, d.timestamp, d.tenant_id, d.mt_dotnet_type, " +
                "d.correlation_id, d.causation_id, d.headers, d.user_name, d.is_archived",
        )

    /** One row of the streams table as a state: Marten's `ISelector<StreamState>.Resolve`. */
    fun readStreamState(rs: ResultSet): StreamState {
        val typeName = rs.getString(3)
        return StreamState(
            if (isGuid) rs.getObject(1, UUID::class.java) else null,
            if (isGuid) null else rs.getString(1),
            rs.getLong(2),
            // never an error: a stream another deployment started still reports its version and its times
            if (typeName.isNullOrEmpty()) null else registry.tryResolveAggregateType(typeName),
            NpgsqlMoments.instantRead(rs.getObject(4, OffsetDateTime::class.java)),
            NpgsqlMoments.instantRead(rs.getObject(5, OffsetDateTime::class.java)),
            rs.getBoolean(6),
            // NOT NULL DEFAULT 0, and read as 0 from a database in the middle of a migration, as Marten reads it
            rs.getLong(7),
        )
    }

    /**
     * The stream's version, 0 when it is not stored: Marten's `BuildCommandForReadingVersionForStream`, the first
     * statement of a fetch for writing. With [forUpdate] the stream's row is locked until the transaction ends.
     */
    fun streamVersion(id: UUID?, key: String?, tenantId: String, forUpdate: Boolean): QueryHandler<Long> =
        StreamVersion(this, id, key, tenantId, forUpdate)

    /**
     * The same select as [streamEvents], folded over each event's type alias and JSON text with no event built:
     * the load of the command pipeline, whose deciders read events as they are stored.
     */
    fun <S> foldStream(id: UUID, tenantId: String, initial: S, evolve: SerializedEventFolder<S>): QueryHandler<S> =
        FoldSerializedEvents(this, id, tenantId, initial, evolve)

    /** One row of the stream select as an event: Marten's `EventDocumentStorage.Resolve`. */
    fun readEvent(rs: ResultSet): Event<*> {
        val alias = rs.getString(2)
        val storedType = rs.getString(9)
        val sequence = rs.getLong(5)
        // an unknown type is its own failure, apart from a body that cannot be read: the remedy is a registration
        var mapping = registry.eventMappingForAlias(alias)
            ?: registry.resolveEventType(storedType)?.let { registry.eventMappingFor(it) }
            ?: throw UnknownEventTypeException(alias, sequence, storedType)
        // Marten's swap to the mapping of the row's own class (EventDocumentStorage.Resolve): two registered types
        // may share an alias, and the stored class name says which of them wrote the row
        if (storedType != null && storedType != mapping.javaTypeName()) {
            registry.registeredMappingForJavaName(storedType)?.let { mapping = it }
        }
        val streamId = if (isGuid) rs.getObject(6, UUID::class.java) else null
        val streamKey = if (isGuid) null else rs.getString(6)
        val tenantId = rs.getString(8)
        val data = try {
            serializer.fromJson(rs.getString(4), mapping.eventType())
        } catch (e: Exception) {
            // marten#6003: the row's stream and tenant are read before its body, so the failure can name them
            throw EventDeserializationFailureException(sequence, alias, e).stream(streamId, streamKey, tenantId)
        }
        val event = mapping.wrap(data)
        event.id(rs.getObject(1, UUID::class.java))
        event.version(rs.getLong(3))
        event.sequence(sequence)
        if (isGuid) event.streamId(streamId) else event.streamKey(streamKey)
        event.timestamp(NpgsqlMoments.instantRead(rs.getObject(7, OffsetDateTime::class.java)))
        event.tenantId(tenantId)
        if (storedType != null) event.javaTypeName(storedType)
        event.correlationId(rs.getString(10))
        event.causationId(rs.getString(11))
        rs.getString(12)?.let { event.headers(readHeaders(it)) }
        event.userName(rs.getString(13))
        event.archived(rs.getBoolean(14))
        return event
    }

    /**
     * [event], whose body is JSON the command pipeline appended, with the tags its data names (#51). The data is read
     * only for a type that can have some: a registered one with a `@DcbTag` member, or any registered one of a store with tag rules.
     */
    fun tagSerialized(event: Event<*>): Event<*> {
        if (tags == null) return event
        val mapping = registry.eventMappingForAlias(event.eventTypeName()) ?: return event
        if (DcbTagMembers.of(mapping.eventType()).isEmpty() && registry.tagRules().isEmpty()) return event
        val typed = mapping.wrap(serializer.fromJson((event.data() as SerializedEventBody).json, mapping.eventType()))
        registry.applyEventTags(typed)
        typed.tags()?.forEach { event.addTag(it) }
        return event
    }

    @Suppress("UNCHECKED_CAST")
    private fun readHeaders(json: String): Map<String, Any?> = serializer.fromJson(json, LinkedHashMap::class.java) as Map<String, Any?>

    /**
     * [event] with its data: an event that came as JSON ([SerializedEventBody]) gets the object of the class its type
     * name is registered for, in place, so that whoever holds the event sees what the save does to it.
     */
    fun withData(event: Event<*>): Event<*> {
        val body = event.data() as? SerializedEventBody ?: return event
        val mapping = registry.eventMappingForAlias(event.eventTypeName()) ?: throw UnknownEventTypeException(event.eventTypeName())
        @Suppress("UNCHECKED_CAST")
        return (event as Event<Any>).data(serializer.fromJson(body.json, mapping.eventType()))
    }

    // ---- aggregating ----

    /**
     * [events] applied in order to [state], or to a new aggregate of [type] when there is none: Marten's
     * `AggregatorFor<T>().BuildAsync(events, session, state)`, then the stream's id written to the aggregate's id
     * member when it has a settable one of the stream's kind (bare or wrapped in a strong-typed id), and the version
     * of the last event to its version member when it has one (JasperFx's `AggregateVersioning`). [state] for no
     * events, and null when the last event deleted the aggregate. [session] is what a handler that asks for a
     * session reads through.
     */
    fun <T : Any> aggregate(type: Class<T>, identity: Any, events: List<Event<*>>, session: ProjectionSession, state: T? = null): T? {
        if (events.isEmpty()) return state
        val evolver = evolverFor(type)
        val id = aggregateIdentity(type, identity)
        var snapshot: T? = state
        for (event in events) snapshot = evolver.evolve(snapshot, id, session, event)
        if (snapshot != null) stamp(type, snapshot, identity, events[events.size - 1].version())
        return snapshot
    }

    /**
     * [events] of any number of streams applied in order to a new aggregate of [type], or null for no events:
     * Marten's `AggregateByTagsAsync`. There is no one stream, so no id is handed to the evolver or written to the
     * aggregate; its version member gets the last event's version, as in JasperFx.
     */
    fun <T : Any> aggregateTagged(type: Class<T>, events: List<Event<*>>, session: ProjectionSession): T? {
        if (events.isEmpty()) return null
        val evolver = evolverFor(type)
        var snapshot: T? = null
        for (event in events) snapshot = evolver.evolve(snapshot, null, session, event)
        if (snapshot != null) stampVersion(type, snapshot, events[events.size - 1].version())
        return snapshot
    }

    /**
     * The aggregate of the longest run of [events] from the first that leaves one: Marten 10.7.0's
     * `buildToLastKnownAsync`. One fold forward finds the last event after which there is an aggregate, and that
     * prefix is then built once from nothing, so the aggregate is the one a walk back from the end would find.
     */
    fun <T : Any> aggregateToLastKnown(type: Class<T>, identity: Any, events: List<Event<*>>, session: ProjectionSession): T? {
        if (events.isEmpty()) return null
        val evolver = evolverFor(type)
        val id = aggregateIdentity(type, identity)
        var state: T? = null
        var lastKnown = 0
        for (i in events.indices) {
            state = evolver.evolve(state, id, session, events[i])
            if (state != null) lastKnown = i + 1
        }
        if (lastKnown == 0) return null
        return aggregate(type, identity, if (lastKnown == events.size) events else events.subList(0, lastKnown), session)
    }

    private fun <T : Any> stamp(type: Class<T>, snapshot: T, identity: Any, lastVersion: Long) {
        val member = identityOf(type)
        if (member != null && member.isSettable) member.ofStream(identity)?.let { member.assign(snapshot, it) }
        stampVersion(type, snapshot, lastVersion)
    }

    /** JasperFx's `AggregateVersioning.TrySetVersion`: put [lastVersion] onto the version member of [snapshot], if [type] has one. */
    fun stampVersion(type: Class<*>, snapshot: Any, lastVersion: Long) {
        val version = versionMember(type)
        if (version != null) {
            version.write!!.invoke(snapshot, if (DocumentMembers.box(version.type) == Int::class.javaObjectType) lastVersion.toInt() else lastVersion)
        }
    }

    /** The id an evolver is handed for the stream [identity]: the aggregate's own id type when that wraps the stream's, as JasperFx's `TId`. */
    private fun aggregateIdentity(type: Class<*>, identity: Any): Any = identityOf(type)?.ofStream(identity) ?: identity

    /**
     * JasperFx's `AggregateVersioning.VersionMemberFor`: a settable `int` or `long` member annotated [Version], else
     * the one called `version`.
     */
    private fun versionMember(type: Class<*>): DocumentMember? {
        val known = versions.get(type)
        if (known != null) return if (known === NO_MEMBER) null else known
        val annotated = DocumentMembers.annotated(type, Version::class.java)?.takeIf {
            val held = DocumentMembers.box(it.type)
            it.isSettable && (held == Int::class.javaObjectType || held == Long::class.javaObjectType)
        }
        val member = annotated ?: DocumentMembers.aggregateVersion(type)
        versions.putIfAbsent(type, member ?: NO_MEMBER)
        return member
    }

    /**
     * The evolver of [type]: the projection registered for it, else the one generated for the type's conventional
     * methods or its own `evolve`, synchronous or asynchronous ([AggregateEvolver]).
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> evolverFor(type: Class<T>): AggregateEvolver<T> {
        evolvers.get(type)?.let { return it as AggregateEvolver<T> }
        val evolver: AggregateEvolver<T> = options.projections.singleStreamFor(type)?.evolver as AggregateEvolver<T>? ?: AggregateEvolver.of(type, null)
        return (evolvers.putIfAbsent(type, evolver) ?: evolver) as AggregateEvolver<T>
    }

    /**
     * The id of a live aggregate of [type], by the document id rule, or null for a type with no id member the rule
     * takes: Marten's `TryGetStorageForLiveAggregation`, which asks for the type's document storage and leaves the
     * identity of a type that cannot be a document alone. No storage is made here, so aggregating a stream live
     * creates no table.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> identityOf(type: Class<T>): DocumentIdentity<T>? {
        val known = identities.get(type)
        if (known != null) return if (known === NO_IDENTITY) null else known as DocumentIdentity<T>
        val identity: DocumentIdentity<T>? = try {
            if (DocumentIdentity.hasIdMember(type)) DocumentIdentity.resolve(type, null) else null
        } catch (_: InvalidDocumentException) {
            null
        }
        identities.putIfAbsent(type, identity ?: NO_IDENTITY)
        return identity
    }

    companion object {
        /** How many columns [appendEventColumns] writes: what a statement adds comes after them. */
        const val EVENT_COLUMN_COUNT = 14

        private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        private val NO_MEMBER = DocumentMember("", Void.TYPE, { null }, null)
        private val NO_IDENTITY = Any()

        /** 0001-01-01T00:00:00Z and 10000-01-01T00:00:00Z in seconds of the epoch: the years a `DateTimeOffset` holds lie between them. */
        private const val FIRST_SECOND_OF_YEAR_1 = -62_135_596_800L
        private const val FIRST_SECOND_OF_YEAR_10000 = 253_402_300_800L
    }
}

/**
 * One stream's events through the store's `mt_quick_append_events`: Marten 10.7.0's `QuickAppendEventsOperation`,
 * for a start and for an append alike in the default append mode.
 *
 *     mt_quick_append_events(stream, stream_type, tenantid, event_ids, event_types, dotnet_types, bodies, bdatas,
 *         [causation_ids, correlation_ids, headers, user_names,] timestamps, [tag_…_values,] expected_version) returns bigint[]
 *
 * - `stream_type` is the aggregate's alias, or null when the stream was given no aggregate type;
 * - `dotnet_types` holds each event's Java class name: .NET reads an event by its alias, and the JVM falls back to
 *   this column for a type nobody registered;
 * - `bodies` is each event's data as the store's serializer writes it, and `bdatas` is null (binary serialization
 *   is a later phase);
 * - the metadata arrays are sent only for the metadata the store keeps, in Marten's order;
 * - `timestamps` is sent under `QuickWithServerTimestamps` only: under `Quick` the function has no such parameter
 *   and stamps each event with `now()`;
 * - `expected_version` is 0 for a start, null for a plain append, and the version a fetch for writing read.
 *
 * The answer is `[the stream's version, seq_1 .. seq_n]`: the events take their versions and sequences from it.
 *
 * Built once per save, after the stream is prepared, with everything it sends held in arrays rented from the unit of
 * work. The events are read when the statement is first written, after the save's inline projections and its
 * before-save listeners, as Marten reads them: what an event projection's enrichment puts on an event's data is in
 * the stored event (#50, measured on 10.7.0). [configureCommand] then writes the same statement however often the page
 * builder asks.
 */
internal class AppendEvents(private val storage: EventStorage, val stream: StreamAction, unitOfWork: UnitOfWork) : StorageOperation, EventOperation {
    private val count = stream.events().size
    private val ids = unitOfWork.rentals.rentUuids(count)
    private val types = unitOfWork.rentals.rentStrings(count)
    private val javaTypes = unitOfWork.rentals.rentStrings(count)
    private val bodies = unitOfWork.rentals.rentStrings(count)
    private val timestamps = if (storage.sendsTimestamps) unitOfWork.rentals.rentStrings(count) else null
    private val causationIds = if (storage.metadata.causationIdEnabled) unitOfWork.rentals.rentStrings(count) else null
    private val correlationIds = if (storage.metadata.correlationIdEnabled) unitOfWork.rentals.rentStrings(count) else null
    private val headers = if (storage.metadata.headersEnabled) unitOfWork.rentals.rentStrings(count) else null
    private val userNames = if (storage.metadata.userNameEnabled) unitOfWork.rentals.rentStrings(count) else null
    // the first tag of each type of each event, by tag type in the order of the function's parameters (#51); filled by
    // [EventTagWrites] once the save's inline projections have run
    internal val tagValues: Array<PooledStringArray>? =
        storage.tags?.let { tags -> Array(tags.types.size) { unitOfWork.rentals.rentStrings(count).also { values -> for (i in 0 until count) values[i] = null } } }
    private val decoded = LongArray(count + 1)
    private var read = false

    // the command pipeline's events come as JSON already, and that JSON is what is stored: kept now, because a
    // listener that asks for the events gets the data in its place ([EventStorage.withData])
    private val serialized: Array<String?>? =
        if (count > 0 && stream.events()[0].data() is SerializedEventBody) Array(count) { (stream.events()[it].data() as? SerializedEventBody)?.json } else null

    private fun readEvents() {
        val events = stream.events()
        for (i in 0 until count) {
            val event = events[i]
            ids[i] = event.id()
            types[i] = event.eventTypeName()
            javaTypes[i] = event.javaTypeName()
            bodies[i] = serialized?.get(i) ?: storage.serializer.toJson(event.data())
            timestamps?.set(i, storage.timestampText(event.timestamp()))
            causationIds?.set(i, event.causationId())
            correlationIds?.set(i, event.correlationId())
            headers?.set(i, event.headers()?.let(storage.serializer::toJson))
            userNames?.set(i, event.userName())
        }
        read = true
    }

    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        if (!read) readEvents()
        builder.append("select ").appendIdentifier(storage.appendFunction).append('(')
        if (storage.isGuid) builder.appendParameter(stream.id()) else builder.appendParameter(stream.key()).append("::varchar")
        builder.append(", ").appendParameter(stream.aggregateTypeName()).append("::varchar, ")
        builder.appendParameter(stream.tenantId()).append("::varchar, ")
        builder.appendParameter(ids).append(", ")
        builder.appendParameter(types).append("::varchar[], ")
        builder.appendParameter(javaTypes).append("::varchar[], ")
        builder.appendJsonbArray(bodies).append(", null::bytea[], ")
        // Marten's order: causation, correlation, headers, user name
        if (causationIds != null) builder.appendParameter(causationIds).append("::varchar[], ")
        if (correlationIds != null) builder.appendParameter(correlationIds).append("::varchar[], ")
        if (headers != null) builder.appendJsonbArray(headers).append(", ")
        if (userNames != null) builder.appendParameter(userNames).append("::varchar[], ")
        // under the Quick mode the function takes no timestamps and stamps each event with now()
        if (timestamps != null) builder.appendParameter(timestamps).append("::timestamptz[], ")
        if (tagValues != null) {
            // Every tag parameter is a varchar[], and each store orders them as it registered its tag types: named, so
            // that a function of another order takes the right values, and one of other tag types takes none
            val tags = storage.tags!!.types
            for (i in tagValues.indices) {
                builder.appendIdentifier(tags[i].parameter).append(" => ").appendParameter(tagValues[i]).append("::varchar[], ")
            }
            builder.append("expected_version => ")
        }
        val expected = stream.expectedVersionOnServer()
        if (expected == null) builder.append("null::bigint") else builder.appendParameter(expected)
        builder.append(')')
    }

    /** Marten's `PostprocessAsync`: the last event has the stream's version, and each event its sequence. */
    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        val rs = result.resultSet
        if (rs == null || !rs.next()) { failures.add(CommandException("mt_quick_append_events returned no row", null)); return }
        val n = PgArrays.decodeLongs(rs.getBytes(1), decoded)
        if (n != count + 1) { failures.add(CommandException("mt_quick_append_events returned $n values for $count events", null)); return }
        val events = stream.events()
        var version = decoded[0]
        for (i in count - 1 downTo 0) events[i].version(version--)
        for (i in 0 until count) events[i].sequence(decoded[i + 1])
        // Marten's check (marten#6325): the function inserted the stream row, so this append started its stream,
        // and under the setting a stream cannot start without its type. Failing the save rolls the row back.
        if (storage.settings.useMandatoryStreamTypeDeclaration && count > 0 && events[0].version() == 1L &&
            stream.actionType() != StreamActionType.START && stream.aggregateType() == null && stream.aggregateTypeName().isNullOrEmpty()
        ) {
            failures.add(MandatoryStreamTypeAppendException(storage.identityOf(stream)))
        }
    }

    /**
     * Marten's `QuickAppendEventsOperationBase.TryTransform`. The function's own version check (MT003), or the
     * streams' key refusing a start that lost a race with another start, is a stream id already in use for a start
     * (`ExistingStreamIdCollisionException`) and a version that moved for anything else
     * (`EventStreamUnexpectedMaxEventIdException`, with the version the function found). A start is the action's
     * type and nothing else, as in Marten: an append that expects version 0 (`appendExpectingVersion(id, n, …)`
     * with `n` events) of a stream that is stored is a version that moved, not a collision. The events' key on
     * the stream and the version refusing a row is two appends that could not see each other: Marten's
     * `EventStreamUnexpectedMaxEventIdExceptionTransform`, which reads the version out of the detail.
     *
     * An archived stream (MT001) is `ArchivedStreamException`. The function raises it after its version check, so
     * it reaches a plain append and an append at the stream's version, never a start.
     */
    override fun transform(e: PSQLException): Throwable? {
        val sem = e.serverErrorMessage
        val state = e.sqlState
        val identity = storage.identityOf(stream)
        val unique = state == SqlStates.UNIQUE_VIOLATION
        if (state == STREAM_ARCHIVED) return ArchivedStreamException(identity, e)
        val start = stream.actionType() == StreamActionType.START
        val lostStartRace = start && unique && sem?.table.let { it == EventTables.STREAMS || it?.startsWith(EventTables.STREAMS + "_") == true }
        if (state == VERSION_MISMATCH || lostStartRace) {
            if (start) return ExistingStreamIdCollisionException(identity, stream.aggregateType(), e)
            val actual = if (state == VERSION_MISMATCH) numberAfter(sem?.message, "actual ") else -1L
            return EventStreamUnexpectedMaxEventIdException(identity, stream.aggregateType(), stream.expectedVersionOnServer() ?: -1L, actual, e)
        }
        if (unique && sem?.table == EventTables.EVENTS && sem.constraint?.contains("stream_and_version") == true) {
            val actual = versionInDetail(sem.detail)
            return EventStreamUnexpectedMaxEventIdException(identity, null, if (actual < 0) -1L else actual - 1, actual, e)
        }
        return null
    }

    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean {
        if (sem.where?.contains(EventFunctions.QUICK_APPEND) == true || sem.routine?.contains(EventFunctions.QUICK_APPEND) == true) return true
        // A row of the event tables refused outside the function. Under the Quick mode that is an insert of a
        // start ([InsertStream], [InsertEvent]): an error raised inside the function names it in its context.
        return !storage.startsInsertTheStream && (sem.table == EventTables.EVENTS || sem.table == EventTables.STREAMS)
    }

    override fun identifies(sem: ServerErrorMessage): Boolean {
        if (!couldHaveRaised(sem)) return false
        val identity = storage.identityOf(stream).toString()
        if (sem.message?.contains(identity) != true && sem.detail?.contains(identity) != true) return false
        // the same stream id under two tenants is two streams: the detail of a key names the tenant, the function's messages do not
        if (sem.sqlState == SqlStates.UNIQUE_VIOLATION && !storage.namesTenantOf(stream, sem)) return false
        // One save can hold two operations on one stream (an append to it and a start of it), and the driver does
        // not say which statement failed. The function's version check names the version it was given, and only
        // the operation that sent that version can have raised it: Marten, which is told the statement, gives
        // the error to that one.
        if (sem.sqlState == VERSION_MISMATCH) {
            val expected = leadingNumberAfter(sem.message, "expected ")
            if (expected >= 0) return stream.expectedVersionOnServer() == expected
        }
        return true
    }

    /**
     * A refusal by the function when the save has the same stream id for several tenants (#49), all at the version the
     * message names: it does not say the tenant, and what it says of the id is true of each of them. A start answers
     * before an append that expects no stream. Marten, which is told the statement, answers for that one.
     */
    override fun transformShared(e: PSQLException): Throwable? {
        val sem = e.serverErrorMessage ?: return null
        if (!identifies(sem)) return null
        if (sem.sqlState == VERSION_MISMATCH && stream.actionType() != StreamActionType.START && stream.expectedVersionOnServer() == 0L) return null
        return transform(e)
    }

    override fun toString(): String = "Append ${stream.events().joinToString { it.eventTypeName() }} to event stream ${storage.identityOf(stream)}"

    companion object {
        /** The SQLSTATE `mt_quick_append_events` raises for a stream that is not at the expected version. */
        const val VERSION_MISMATCH = "MT003"

        /** The SQLSTATE `mt_quick_append_events` raises for a stream that is archived. */
        const val STREAM_ARCHIVED = "MT001"

        /** The number that follows the last [marker] in [text], or -1: Marten's `ReadActualVersion`. */
        fun numberAfter(text: String?, marker: String): Long {
            val at = text?.lastIndexOf(marker) ?: -1
            return if (at < 0) -1L else text!!.substring(at + marker.length).trim().toLongOrNull() ?: -1L
        }

        /** The digits that follow the last [marker] in [text], whatever comes after them, or -1. */
        fun leadingNumberAfter(text: String?, marker: String): Long {
            val at = text?.lastIndexOf(marker) ?: -1
            if (at < 0) return -1L
            val digits = text!!.substring(at + marker.length).takeWhile { it in '0'..'9' }
            return digits.toLongOrNull() ?: -1L
        }

        /** The version in `Key (stream_id, version)=(…, 7) already exists.`, or -1. */
        fun versionInDetail(detail: String?): Long {
            val end = detail?.lastIndexOf(") already exists") ?: -1
            if (end < 0) return -1L
            val start = detail!!.lastIndexOf(", ", end)
            return if (start < 0) -1L else detail.substring(start + 2, end).trim().toLongOrNull() ?: -1L
        }
    }
}

/**
 * The stream's row of a start under the `Quick` mode: Marten 10.7.0's `InsertStream`
 * (`insert into mt_streams (id, type, version, tenant_id) values (…)`), with the version the stream has after its
 * events. A stream that is stored refuses the row over its key, before any event of the start draws a sequence:
 * `ExistingStreamIdCollisionException`, Marten's `MapInsertStreamException`.
 */
internal class InsertStream(private val storage: EventStorage, val stream: StreamAction) : StorageOperation, EventOperation {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("insert into ").appendIdentifier(storage.streamsTable).append(" (id, type, version, tenant_id) values (")
        if (storage.isGuid) builder.appendParameter(stream.id()) else builder.appendParameter(stream.key())
        builder.append(", ").appendParameter(stream.aggregateTypeName()).append(", ").appendParameter(stream.version())
        builder.append(", ").appendParameter(stream.tenantId()).append(')')
    }

    override fun transform(e: PSQLException): Throwable? =
        if (e.sqlState == SqlStates.UNIQUE_VIOLATION && isStreams(e.serverErrorMessage?.table)) {
            ExistingStreamIdCollisionException(storage.identityOf(stream), stream.aggregateType(), e)
        } else null

    /** The insert is a plain statement: an error on the streams' table raised inside the append function is not its own. */
    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean =
        isStreams(sem.table) && sem.where?.contains(EventFunctions.QUICK_APPEND) != true

    override fun identifies(sem: ServerErrorMessage): Boolean =
        couldHaveRaised(sem) && sem.detail?.contains(storage.identityOf(stream).toString()) == true && storage.namesTenantOf(stream, sem)

    private fun isStreams(table: String?): Boolean = table == EventTables.STREAMS || table?.startsWith(EventTables.STREAMS + "_") == true

    override fun toString(): String = "Insert event stream ${storage.identityOf(stream)}"
}

/**
 * One event of a start under the `Quick` mode: Marten 10.7.0's per-event insert
 * (`QuickAppendEventWithVersionReadingSequenceOperation`), with the columns in Marten's order, the sequence drawn
 * in the statement and handed back (`nextval(…)) returning seq_id`, marten#5454), so the event knows its number
 * and a save that fails after this answer was read has it filled by a tombstone.
 *
 * The timestamp is the event's: the one the application gave it, else the store's clock at the save, cut as
 * Npgsql cuts it. A start is the one write under `Quick` that the server does not stamp, as in Marten.
 */
internal class InsertEvent(private val storage: EventStorage, val stream: StreamAction, private val event: Event<*>) : StorageOperation, EventOperation {
    // read when the statement is first written, as [AppendEvents] reads its events; JSON that came as such is kept
    private val serialized: String? = (event.data() as? SerializedEventBody)?.json
    private var body: String? = null
    private var timestamp: String? = null
    private var headers: String? = null

    private fun readEvent(): String {
        timestamp = storage.timestampText(event.timestamp())
        headers = if (storage.metadata.headersEnabled) event.headers()?.let(storage.serializer::toJson) else null
        return (serialized ?: storage.serializer.toJson(event.data())).also { body = it }
    }

    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        val metadata = storage.metadata
        val data = body ?: readEvent()
        builder.append("insert into ").appendIdentifier(storage.eventsTable)
            .append(" (data, type, mt_dotnet_type, bdata, id, stream_id, version, timestamp, tenant_id")
        // Marten's order: causation, correlation, headers, user name
        if (metadata.causationIdEnabled) builder.append(", causation_id")
        if (metadata.correlationIdEnabled) builder.append(", correlation_id")
        if (metadata.headersEnabled) builder.append(", headers")
        if (metadata.userNameEnabled) builder.append(", user_name")
        builder.append(", seq_id) values (").appendJsonb(data).append(", ")
            .appendParameter(event.eventTypeName()).append(", ").appendParameter(event.javaTypeName()).append(", null, ")
            .appendParameter(event.id()).append(", ")
        if (storage.isGuid) builder.appendParameter(stream.id()) else builder.appendParameter(stream.key())
        builder.append(", ").appendParameter(event.version()).append(", ").appendParameter(timestamp).append("::timestamptz, ")
            .appendParameter(event.tenantId())
        if (metadata.causationIdEnabled) builder.append(", ").appendParameter(event.causationId())
        if (metadata.correlationIdEnabled) builder.append(", ").appendParameter(event.correlationId())
        if (metadata.headersEnabled) builder.append(", ").appendJsonb(headers)
        if (metadata.userNameEnabled) builder.append(", ").appendParameter(event.userName())
        builder.append(", nextval(").appendEscapedLiteral(storage.eventsSequence.sql).append(")) returning seq_id")
    }

    /** Marten's `QuickAppendEventWithVersionReadingSequenceOperation.Postprocess`: the event takes the sequence the row drew. */
    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        val rs = result.resultSet
        if (rs == null || !rs.next()) { failures.add(CommandException("the insert of an event returned no sequence", null)); return }
        event.sequence(rs.getLong(1))
    }

    /** Marten's `EventStreamUnexpectedMaxEventIdExceptionTransform`: the events' key on the stream and the version refused the row. */
    override fun transform(e: PSQLException): Throwable? {
        val sem = e.serverErrorMessage ?: return null
        if (e.sqlState == SqlStates.UNIQUE_VIOLATION && sem.table == EventTables.EVENTS && sem.constraint?.contains("stream_and_version") == true) {
            val actual = AppendEvents.versionInDetail(sem.detail)
            return EventStreamUnexpectedMaxEventIdException(storage.identityOf(stream), null, if (actual < 0) -1L else actual - 1, actual, e)
        }
        return null
    }

    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean =
        sem.table == EventTables.EVENTS && sem.where?.contains(EventFunctions.QUICK_APPEND) != true

    override fun identifies(sem: ServerErrorMessage): Boolean =
        couldHaveRaised(sem) && sem.detail?.let { it.contains(storage.identityOf(stream).toString()) || it.contains(event.id().toString()) } == true

    override fun toString(): String = "Insert ${event.eventTypeName()} into event stream ${storage.identityOf(stream)}"
}

/**
 * Marten 10.7.0's `LockStreamsForAppend` (marten#6083): the `mt_streams` rows of every stream a save appends to,
 * locked in one statement and one order ahead of the appends, with the lock the appends take themselves. A stream
 * that is not stored has no row to lock; its append inserts it.
 */
internal class LockStreamsForAppend(private val storage: EventStorage, streams: List<StreamAction>, unitOfWork: UnitOfWork) : StorageOperation, EventOperation {
    private val count = streams.size
    private val ids = if (storage.isGuid) unitOfWork.rentals.rentUuids(count) else null
    private val keys = if (storage.isGuid) null else unitOfWork.rentals.rentStrings(count)
    private val tenants = if (storage.conjoined) unitOfWork.rentals.rentStrings(count) else null

    init {
        for (i in 0 until count) {
            val stream = streams[i]
            ids?.set(i, stream.id())
            keys?.set(i, stream.key())
            tenants?.set(i, stream.tenantId())
        }
    }

    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select 1 from ").appendIdentifier(storage.streamsTable)
        if (tenants != null) {
            builder.append(" where (id, tenant_id) in (select * from unnest(")
            identities(builder)
            builder.append(", ").appendParameter(tenants).append("::varchar[])) order by id, tenant_id")
        } else {
            builder.append(" where id = any(")
            identities(builder)
            builder.append(") order by id")
        }
        if (storage.exclusiveStreamLock) builder.append(" for update") else builder.append(" for no key update")
    }

    private fun identities(builder: CommandBuilder) {
        if (ids != null) builder.appendParameter(ids) else builder.appendParameter(keys!!).append("::varchar[]")
    }

    override fun toString(): String = "Lock $count streams for append"
}

/**
 * The events of one stream: Marten's `EventStatement` for a stream, which leaves out the archived events, and the
 * skipped ones (`EnableEventSkippingInProjectionsOrSubscriptions`, on in Marten 10), and orders by `seq_id`.
 */
internal class StreamEvents(
    private val storage: EventStorage,
    private val id: UUID?,
    private val key: String?,
    private val tenantId: String,
    private val version: Long = 0,
    private val timestamp: String? = null,
    private val fromVersion: Long = 0,
) : QueryHandler<List<Event<*>>> {
    override fun configureCommand(builder: CommandBuilder) {
        storage.appendEventSelect(builder).append(" where d.is_archived = FALSE and d.is_skipped = FALSE")
        // Marten's order (EventStatement.writeWhereClause); 0 and null are no bound
        if (version != 0L) builder.append(" and d.version <= ").appendParameter(version)
        if (fromVersion != 0L) builder.append(" and d.version >= ").appendParameter(fromVersion)
        if (timestamp != null) builder.append(" and d.timestamp <= ").appendParameter(timestamp).append("::timestamptz")
        if (storage.conjoined) builder.append(" and d.tenant_id = ").appendParameter(tenantId)
        builder.append(" and d.stream_id = ")
        if (id != null) builder.appendParameter(id) else builder.appendParameter(key)
        builder.append(" order by d.seq_id")
    }

    override fun handle(rs: ResultSet, index: Int): List<Event<*>> {
        val events = ArrayList<Event<*>>()
        while (rs.next()) events.add(storage.readEvent(rs))
        return events
    }
}

/**
 * One event by its id: Marten's `SingleEventQueryHandler`, `<the event select> where id = ?`, with no filter on
 * archived or on skipped events: an id names one row.
 *
 * Under conjoined tenancy the row is the session's tenant's (#47): `and d.tenant_id = ?`, the tenant bound as the
 * document load binds it, so an event of another tenant is not found, as an id nobody has. Marten 10.7.0 has no
 * such filter and loads any tenant's event (JasperFx/marten#6464).
 */
internal class SingleEvent(
    private val storage: EventStorage,
    private val eventId: UUID,
    private val tenantId: String,
) : QueryHandler<Event<*>> {
    override fun configureCommand(builder: CommandBuilder) {
        storage.appendEventSelect(builder).append(" where d.id = ").appendParameter(eventId)
        if (storage.conjoined) builder.append(" and d.tenant_id = ").appendParameter(tenantId)
    }

    override fun handle(rs: ResultSet, index: Int): Event<*>? = if (rs.next()) storage.readEvent(rs) else null
}

/**
 * One page of the events an [EventQuery] matches and the number of events it matches, as two statements of one
 * composite: Marten's `QueryEventsAsync`, which sends the count and the page as two commands. The filters are
 * Marten's, in the order its LINQ provider writes them: archived events are left out and skipped ones are not, and
 * the order is `seq_id`.
 *
 * The stream filter is text, and Marten reads it by its shape, whatever the store's identity: a text .NET's
 * `Guid.TryParse` takes names a Guid stream, any other a stream key. The one that is not the store's identity is
 * no stream of this store ([matchesNothing]).
 */
internal class EventQueryRead(
    private val storage: EventStorage,
    private val query: EventQuery,
    private val tenantId: String,
) : QueryHandler<PagedEvents> {
    private val pageNumber = if (query.pageNumber() <= 0) 1 else query.pageNumber()
    private val typeNames = query.combinedEventTypeNames()
    private val streamId: UUID? = query.streamId()?.let(GuidText::tryParse)
    private val timestampFrom = query.timestampFrom()?.let(storage::timestampBound)
    private val timestampTo = query.timestampTo()?.let(storage::timestampBound)
    private val tagConditions: TagConditions? = query.tagConditions()?.let { TagConditions(storage, it) }
    private val tagTexts: TagTexts? = query.tagValues().takeIf { it.isNotEmpty() }?.let { TagTexts(storage, it) }
    private val tagColumns: EventTagColumns? = if (query.includeTags()) EventTagColumns(storage) else null
    private var total = 0L

    /** The stream filter names a stream of the other identity: no event of this store is in such a stream. */
    val matchesNothing: Boolean = query.streamId() != null && (streamId != null) != storage.isGuid

    /** The answer when [matchesNothing]: nothing is sent for it. */
    fun emptyPage(): PagedEvents = PagedEvents(emptyList(), 0, pageNumber, query.pageSize())

    override val statementCount: Int get() = 2

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select count(*) as number from ").appendIdentifier(storage.eventsTable).append(" as d")
        appendWhere(builder)
        builder.startNewCommand()
        storage.appendEventColumns(builder.append("select "))
        tagColumns?.appendTo(builder)
        builder.append(" from ").appendIdentifier(storage.eventsTable).append(" as d")
        appendWhere(builder)
        // a long, where Marten's offset is an int that wraps
        builder.append(" order by d.seq_id OFFSET ").appendParameter((pageNumber - 1).toLong() * query.pageSize())
            .append(" LIMIT ").appendParameter(query.pageSize())
    }

    private fun appendWhere(builder: CommandBuilder) {
        builder.append(" where ")
        // a tenant named by the query replaces the session's own, as Marten's TenantIsOneOf does
        query.tenantId()?.let { builder.append("tenant_id = ANY(").appendParameter(arrayOf<String?>(it)).append(") and ") }
        query.sequenceCeiling()?.let { builder.append("d.seq_id <= ").appendParameter(it).append(" and ") }
        query.sequenceFloor()?.let { builder.append("d.seq_id >= ").appendParameter(it).append(" and ") }
        if (timestampTo != null) builder.append("d.timestamp <= ").appendParameter(timestampTo).append("::timestamptz and ")
        if (timestampFrom != null) builder.append("d.timestamp >= ").appendParameter(timestampFrom).append("::timestamptz and ")
        query.userName()?.let { builder.append("d.user_name = ").appendParameter(it).append(" and ") }
        query.causationId()?.let { builder.append("d.causation_id = ").appendParameter(it).append(" and ") }
        query.correlationId()?.let { builder.append("d.correlation_id = ").appendParameter(it).append(" and ") }
        if (query.streamId() != null) {
            builder.append("d.stream_id = ")
            if (streamId != null) builder.appendParameter(streamId) else builder.appendParameter(query.streamId())
            builder.append(" and ")
        }
        if (typeNames.size == 1) {
            builder.append("d.type = ").appendParameter(typeNames[0]).append(" and ")
        } else if (typeNames.size > 1) {
            builder.append("d.type = ANY(").appendParameter(typeNames.toTypedArray<String?>()).append(") and ")
        }
        builder.append("d.is_archived = FALSE")
        if (storage.conjoined && query.tenantId() == null) builder.append(" and d.tenant_id = ").appendParameter(tenantId)
        // the tags of the tenant whose events these are
        val tagTenant = query.tenantId() ?: tenantId
        if (tagConditions != null) tagConditions.appendTo(builder.append(" and "), "d", tagTenant)
        tagTexts?.appendTo(builder, tagTenant)
    }

    override fun handle(rs: ResultSet, index: Int): PagedEvents? {
        if (index == 0) {
            total = if (rs.next()) rs.getLong(1) else 0L
            return null
        }

        val events = ArrayList<EventEnvelope<*>>()
        while (rs.next()) events.add(storage.readEvent(rs).also { tagColumns?.read(rs, it) })
        return PagedEvents(events, total, pageNumber, query.pageSize())
    }
}

/**
 * A stream's row: Marten's `StreamStateSql` and its closed-shape handler,
 * `select id, version, type, timestamp, created, is_archived, compacted_version from mt_streams where id = ?
 * [and tenant_id = ?]`. No filter on archived streams: an archived stream has a state.
 */
internal class StreamStateRead(
    private val storage: EventStorage,
    private val id: UUID?,
    private val key: String?,
    private val tenantId: String,
) : QueryHandler<StreamState> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select id, version, type, timestamp, created, is_archived, compacted_version from ")
            .appendIdentifier(storage.streamsTable).append(" where id = ")
        if (id != null) builder.appendParameter(id) else builder.appendParameter(key)
        if (storage.conjoined) builder.append(" and tenant_id = ").appendParameter(tenantId)
    }

    override fun handle(rs: ResultSet, index: Int): StreamState? = if (rs.next()) storage.readStreamState(rs) else null
}

/**
 * The body of an event that is JSON already: what the command pipeline appends for a decider's `NewEvent`. The
 * append writes [json] as it is, under the type alias the event carries, with no class name.
 */
internal class SerializedEventBody(@JvmField val json: String)

/** One step of a fold over stored events: the state, the event's type alias and its JSON. */
internal fun interface SerializedEventFolder<S> {
    fun evolve(state: S, type: String, json: String): S
}

/** [StreamEvents]' rows (the same events, in the same order) folded as stored text. */
internal class FoldSerializedEvents<S>(
    private val storage: EventStorage,
    private val id: UUID,
    private val tenantId: String,
    private val initial: S,
    private val folder: SerializedEventFolder<S>,
) : QueryHandler<S> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select d.type, d.data from ").appendIdentifier(storage.eventsTable)
            .append(" as d where d.is_archived = FALSE and d.is_skipped = FALSE")
        if (storage.conjoined) builder.append(" and d.tenant_id = ").appendParameter(tenantId)
        builder.append(" and d.stream_id = ").appendParameter(id).append(" order by d.seq_id")
    }

    override fun handle(rs: ResultSet, index: Int): S {
        var state = initial
        while (rs.next()) state = folder.evolve(state, rs.getString(1), rs.getString(2))
        return state
    }
}

/** `select version from mt_streams where id = ? [and tenant_id = ?] [for update]`, as Marten writes it for a fetch for writing. */
internal class StreamVersion(
    private val storage: EventStorage,
    private val id: UUID?,
    private val key: String?,
    private val tenantId: String,
    private val forUpdate: Boolean,
) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select version from ").appendIdentifier(storage.streamsTable).append(" where id = ")
        if (id != null) builder.appendParameter(id) else builder.appendParameter(key)
        if (storage.conjoined) builder.append(" and tenant_id = ").appendParameter(tenantId)
        if (forUpdate) builder.append(" for update")
    }

    override fun handle(rs: ResultSet, index: Int): Long = if (rs.next()) rs.getLong(1) else 0L
}

/**
 * Weasel's `AssertStreamVersionOperation` as Marten 10.7.0 queues it: for a stream with no events to append whose
 * handle asked for consistency, read the version and compare. A stream that is not stored is at version 0, which
 * is a conflict only when another version was expected (marten#5345).
 */
internal class AssertStreamVersion(private val storage: EventStorage, private val stream: StreamAction) : StorageOperation, EventOperation {
    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select version from ").appendIdentifier(storage.streamsTable).append(" where id = ")
        if (storage.isGuid) builder.appendParameter(stream.id()) else builder.appendParameter(stream.key())
        if (storage.conjoined) builder.append(" and tenant_id = ").appendParameter(stream.tenantId())
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        val rs = result.resultSet
        val expected = stream.expectedVersionOnServer() ?: return
        val actual = if (rs != null && rs.next()) rs.getLong(1) else 0L
        if (actual != expected) {
            failures.add(EventStreamUnexpectedMaxEventIdException(storage.identityOf(stream), stream.aggregateType(), expected, actual))
        }
    }

    override fun toString(): String = "Assert that event stream ${storage.identityOf(stream)} is at version ${stream.expectedVersionOnServer()}"
}
