package net.jasperfx.marten.sessions

import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.PagedEvents
import net.jasperfx.events.EventStream
import net.jasperfx.events.NonExistentStreamException
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamActionType
import net.jasperfx.events.StreamLockedException
import net.jasperfx.events.StreamState
import net.jasperfx.events.tags.EventBoundary
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.TaggedEventBoundary
import net.jasperfx.marten.NewEvent
import net.jasperfx.marten.events.EventOperation
import net.jasperfx.marten.events.EventStorage
import net.jasperfx.marten.events.EventStoreOperations
import net.jasperfx.marten.events.SerializedEventBody
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork
import java.time.Instant
import java.util.UUID
import java.util.function.Consumer

/** A stream a session will write at its next save, with the session of its tenant: an entry of Marten's `WorkTracker.Streams`. */
internal class PendingStream(val action: StreamAction, val session: SessionImpl) {
    /** The version `projectLatestForCommit` built its answer at, which the save checks: Marten's `PinVersionForCommit`. */
    var pinnedVersion: Long? = null
}

/**
 * `session.events` (#8): Marten's `EventStore` on a session. A start or an append is kept as a `StreamAction` until
 * the save, which prepares each one and writes it with one statement ([queue]); a read is one round trip at the call.
 */
internal class SessionEvents(private val session: SessionImpl) : EventStoreOperations {
    private val core: SessionCore get() = session.core
    private val storage: EventStorage get() = core.store.events

    // ---- reads ----

    override fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: UUID): T? =
        aggregateStream(aggregateType, streamId, 0L, null, null, 0L)

    override fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: UUID, version: Long): T? =
        aggregateStream(aggregateType, streamId, version, null, null, 0L)

    override fun <T : Any> aggregateStream(
        aggregateType: Class<T>, streamId: UUID, version: Long, timestamp: Instant?, state: T?, fromVersion: Long,
    ): T? {
        core.assertOpen()
        storage.assertGuidIdentity()
        return aggregate(aggregateType, streamId, version, state, storage.streamEvents(streamId, null, session.tenantId, version, timestamp, fromVersion))
    }

    override fun <T : Any> aggregateStream(aggregateType: Class<T>, streamKey: String): T? =
        aggregateStream(aggregateType, streamKey, 0L, null, null, 0L)

    override fun <T : Any> aggregateStream(aggregateType: Class<T>, streamKey: String, version: Long): T? =
        aggregateStream(aggregateType, streamKey, version, null, null, 0L)

    override fun <T : Any> aggregateStream(
        aggregateType: Class<T>, streamKey: String, version: Long, timestamp: Instant?, state: T?, fromVersion: Long,
    ): T? {
        core.assertOpen()
        storage.assertStringIdentity()
        return aggregate(aggregateType, streamKey, version, state, storage.streamEvents(null, streamKey, session.tenantId, version, timestamp, fromVersion))
    }

    // A stream named by a declared stream id type: the value it wraps, then as for that value
    override fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: Any): T? =
        aggregateStream(aggregateType, streamId, 0L, null, null, 0L)

    override fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: Any, version: Long): T? =
        aggregateStream(aggregateType, streamId, version, null, null, 0L)

    override fun <T : Any> aggregateStream(
        aggregateType: Class<T>, streamId: Any, version: Long, timestamp: Instant?, state: T?, fromVersion: Long,
    ): T? =
        when (val id = storage.readStreamIdOf(streamId)) {
            is UUID -> aggregateStream(aggregateType, id, version, timestamp, state, fromVersion)
            else -> aggregateStream(aggregateType, id as String, version, timestamp, state, fromVersion)
        }

    override fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamId: UUID): T? =
        aggregateStreamToLastKnown(aggregateType, streamId, 0L, null)

    override fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamId: UUID, version: Long, timestamp: Instant?): T? {
        core.assertOpen()
        storage.assertGuidIdentity()
        return aggregateToLastKnown(aggregateType, streamId, version, storage.streamEvents(streamId, null, session.tenantId, version, timestamp, 0L))
    }

    override fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamKey: String): T? =
        aggregateStreamToLastKnown(aggregateType, streamKey, 0L, null)

    override fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamKey: String, version: Long, timestamp: Instant?): T? {
        core.assertOpen()
        storage.assertStringIdentity()
        return aggregateToLastKnown(aggregateType, streamKey, version, storage.streamEvents(null, streamKey, session.tenantId, version, timestamp, 0L))
    }

    override fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamId: Any): T? =
        aggregateStreamToLastKnown(aggregateType, streamId, 0L, null)

    override fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamId: Any, version: Long, timestamp: Instant?): T? =
        when (val id = storage.readStreamIdOf(streamId)) {
            is UUID -> aggregateStreamToLastKnown(aggregateType, id, version, timestamp)
            else -> aggregateStreamToLastKnown(aggregateType, id as String, version, timestamp)
        }

    // Marten's AggregateStreamAsync: the one round trip is the bounded read of the stream (#44's statement)
    private fun <T : Any> aggregate(type: Class<T>, identity: Any, version: Long, state: T?, handler: QueryHandler<List<Event<*>>>): T? {
        val read = events(handler)
        if (read.isEmpty()) return state
        // a version past the end of the stream is no version of it
        if (version != 0L && version > read[read.size - 1].version()) return null
        return storage.aggregate(type, identity, read, session.projectionSession, state)
    }

    // Marten's AggregateStreamToLastKnownAsync
    private fun <T : Any> aggregateToLastKnown(type: Class<T>, identity: Any, version: Long, handler: QueryHandler<List<Event<*>>>): T? {
        val read = events(handler)
        if (read.isEmpty()) return null
        if (version != 0L && version > read[read.size - 1].version()) return null
        return storage.aggregateToLastKnown(type, identity, read, session.projectionSession)
    }

    override fun fetchStream(streamId: UUID): List<EventEnvelope<*>> = fetchStream(streamId, 0L, null, 0L)

    override fun fetchStream(streamId: UUID, version: Long): List<EventEnvelope<*>> = fetchStream(streamId, version, null, 0L)

    override fun fetchStream(streamId: UUID, version: Long, timestamp: Instant?, fromVersion: Long): List<EventEnvelope<*>> {
        core.assertOpen()
        storage.assertGuidIdentity()
        return events(storage.streamEvents(streamId, null, session.tenantId, version, timestamp, fromVersion))
    }

    override fun fetchStream(streamKey: String): List<EventEnvelope<*>> = fetchStream(streamKey, 0L, null, 0L)

    override fun fetchStream(streamKey: String, version: Long): List<EventEnvelope<*>> = fetchStream(streamKey, version, null, 0L)

    override fun fetchStream(streamKey: String, version: Long, timestamp: Instant?, fromVersion: Long): List<EventEnvelope<*>> {
        core.assertOpen()
        storage.assertStringIdentity()
        return events(storage.streamEvents(null, streamKey, session.tenantId, version, timestamp, fromVersion))
    }

    // A stream named by a declared stream id type: the value it wraps, then as for that value (what the writes do)
    override fun fetchStream(streamId: Any): List<EventEnvelope<*>> = fetchStream(streamId, 0L, null, 0L)

    override fun fetchStream(streamId: Any, version: Long): List<EventEnvelope<*>> = fetchStream(streamId, version, null, 0L)

    override fun fetchStream(streamId: Any, version: Long, timestamp: Instant?, fromVersion: Long): List<EventEnvelope<*>> =
        when (val id = storage.readStreamIdOf(streamId)) {
            is UUID -> fetchStream(id, version, timestamp, fromVersion)
            else -> fetchStream(id as String, version, timestamp, fromVersion)
        }

    override fun fetchStreamState(streamId: Any): StreamState? =
        when (val id = storage.readStreamIdOf(streamId)) {
            is UUID -> fetchStreamState(id)
            else -> fetchStreamState(id as String)
        }

    private fun events(handler: QueryHandler<List<Event<*>>>): List<Event<*>> {
        storage.ensureStorage()
        return session.read(handler) ?: emptyList()
    }

    override fun fetchStreamState(streamId: UUID): StreamState? {
        core.assertOpen()
        // Marten 10.7.0 has no guard here, and a Guid against a string store fails in its driver with the same
        // kind of exception (measured). A key on a Guid store answers null, below: the owner's answer on #44 is to
        // follow Marten on both (the missing guard is JasperFx/marten#6462).
        storage.assertGuidIdentity()
        storage.ensureStorage()
        return session.read(storage.streamState(streamId, null, session.tenantId))
    }

    override fun fetchStreamState(streamKey: String): StreamState? {
        core.assertOpen()
        // Marten 10.7.0: a key against a store of Guid ids names no stream (it binds the empty Guid, measured)
        if (storage.isGuid) return null
        storage.ensureStorage()
        return session.read(storage.streamState(null, streamKey, session.tenantId))
    }

    override fun load(eventId: UUID): EventEnvelope<*>? {
        core.assertOpen()
        storage.ensureStorage()
        return session.read(storage.singleEvent(eventId, session.tenantId))
    }

    override fun <T : Any> load(eventType: Class<T>, eventId: UUID): EventEnvelope<T>? {
        core.assertOpen()
        storage.registerLoadedType(eventType)
        storage.ensureStorage()
        val event = session.read(storage.singleEvent(eventId, session.tenantId)) ?: return null
        return storage.typed(eventType, event)
    }

    override fun queryEvents(query: EventQuery): PagedEvents {
        core.assertOpen()
        // first of all, as in Marten: a filter this store cannot honor is refused by name, never ignored
        query.assertFiltersAreSupported(storage.supportedQueryFilters)
        // Marten sends it, and the server refuses its LIMIT (2201W) after the count has run
        require(query.pageSize() >= 0) { "The page size of an event query cannot be negative, and it is " + query.pageSize() }
        val read = storage.eventQuery(query, session.tenantId)
        if (read.matchesNothing) return read.emptyPage()
        storage.ensureStorage()
        return session.read(read) ?: read.emptyPage()
    }

    // ---- reads by tags (#51) ----

    override fun queryByTags(query: EventTagQuery): List<EventEnvelope<*>> = queryByTags(query, false)

    override fun queryByTags(query: EventTagQuery, includeTags: Boolean): List<EventEnvelope<*>> {
        core.assertOpen()
        return events(storage.eventsByTags(query, session.tenantId, includeTags))
    }

    override fun <T : Any> aggregateByTags(aggregateType: Class<T>, query: EventTagQuery): T? {
        core.assertOpen()
        return storage.aggregateTagged(aggregateType, events(storage.eventsByTags(query, session.tenantId, false)), session.projectionSession)
    }

    override fun eventsExist(query: EventTagQuery): Boolean {
        core.assertOpen()
        val handler = storage.eventsExist(query, session.tenantId)
        storage.ensureStorage()
        return session.read(handler) ?: false
    }

    // ---- starting a stream ----

    override fun startStream(aggregateType: Class<*>, id: UUID, vararg events: Any): StreamAction = start(aggregateType, id, events)
    override fun startStream(aggregateType: Class<*>, id: UUID, events: Iterable<*>): StreamAction = start(aggregateType, id, arrayOf(events))
    override fun startStream(aggregateType: Class<*>, streamKey: String, vararg events: Any): StreamAction = start(aggregateType, streamKey, events)
    override fun startStream(aggregateType: Class<*>, streamKey: String, events: Iterable<*>): StreamAction = start(aggregateType, streamKey, arrayOf(events))
    override fun startStream(id: UUID, vararg events: Any): StreamAction = start(null, id, events)
    override fun startStream(id: UUID, events: Iterable<*>): StreamAction = start(null, id, arrayOf(events))
    override fun startStream(streamKey: String, vararg events: Any): StreamAction = start(null, streamKey, events)
    override fun startStream(streamKey: String, events: Iterable<*>): StreamAction = start(null, streamKey, arrayOf(events))

    override fun startStream(aggregateType: Class<*>, streamId: Any, vararg events: Any): StreamAction = startNamed(aggregateType, streamId, events)
    override fun startStream(aggregateType: Class<*>, streamId: Any, events: Iterable<*>): StreamAction = startNamed(aggregateType, streamId, arrayOf(events))
    override fun startStream(streamId: Any, vararg events: Any): StreamAction = startNamed(null, streamId, events)
    override fun startStream(streamId: Any, events: Iterable<*>): StreamAction = startNamed(null, streamId, arrayOf(events))

    /** A start that names its stream by a declared stream id type: the value it wraps, then as for that value. */
    private fun startNamed(aggregateType: Class<*>?, streamId: Any, events: Array<out Any>): StreamAction =
        when (val id = storage.streamIdOf(streamId)) {
            is UUID -> start(aggregateType, id, events)
            else -> start(aggregateType, id as String, events)
        }

    override fun startNewStream(aggregateType: Class<*>, vararg events: Any): StreamAction = startNew(aggregateType, events)
    override fun startNewStream(aggregateType: Class<*>, events: Iterable<*>): StreamAction = startNew(aggregateType, arrayOf(events))

    /** Marten's `startNewStream`: a sequential Guid, or a random one as text where streams are named by a string. */
    private fun startNew(aggregateType: Class<*>, events: Array<out Any>): StreamAction =
        if (storage.isGuid) start(aggregateType, storage.registry.streamIdGenerator().get(), events)
        else start(aggregateType, UUID.randomUUID().toString(), events)

    /**
     * Refuses an append made from a before-save listener: the save that called the listener prepared its events
     * (their tenant, timestamps and the session's metadata) and built their statements before it, so the event could
     * only be lost or written unprepared. Marten 10.7.0 does one or the other (measured, `docs/marten/EVENTS.md`).
     */
    fun assertAppendable() {
        check(!core.projecting) {
            "Events cannot be appended from an inline projection: this save's events were prepared before its projections ran. " +
                "Append them before saveChanges(), or in a unit of work of their own"
        }
        check(!core.eventsPrepared) {
            "Events cannot be appended from a before-save listener: this save's events were prepared before its listeners ran. " +
                "Append before saveChanges(), or from a SessionHandler of the command pipeline"
        }
        // a stream handle appends without asking the session whether it still writes
        core.sealedBecause?.let { throw IllegalStateException(it) }
    }

    private fun start(aggregateType: Class<*>?, id: UUID, events: Array<out Any>): StreamAction {
        session.assertWritable()
        assertAppendable()
        storage.assertGuidIdentity()
        storage.assertStreamId(id)
        storage.assertStreamTypeDeclared(aggregateType)
        return track(StreamAction.start(storage.registry, id, *events).aggregateType(aggregateType))
    }

    private fun start(aggregateType: Class<*>?, key: String, events: Array<out Any>): StreamAction {
        session.assertWritable()
        assertAppendable()
        storage.assertStringIdentity()
        storage.assertStreamKey(key)
        storage.assertStreamTypeDeclared(aggregateType)
        return track(StreamAction.start(storage.registry, key, *events).aggregateType(aggregateType))
    }

    override fun buildEvent(data: Any): Event<*> = storage.registry.buildEvent(data)

    // ---- appending ----

    override fun append(streamId: UUID, vararg events: Any): StreamAction = appendTo(streamId, events)
    override fun append(streamId: UUID, events: Iterable<*>): StreamAction = appendTo(streamId, arrayOf(events))
    override fun append(streamKey: String, vararg events: Any): StreamAction = appendTo(streamKey, events)
    override fun append(streamKey: String, events: Iterable<*>): StreamAction = appendTo(streamKey, arrayOf(events))

    override fun append(streamId: Any, vararg events: Any): StreamAction = appendToNamed(streamId, events)
    override fun append(streamId: Any, events: Iterable<*>): StreamAction = appendToNamed(streamId, arrayOf(events))

    private fun appendToNamed(streamId: Any, events: Array<out Any>, expectedVersion: Long? = null): StreamAction =
        when (val id = storage.streamIdOf(streamId)) {
            is UUID -> appendTo(id, events, expectedVersion)
            else -> appendTo(id as String, events, expectedVersion)
        }

    /**
     * Marten's `EventGraph.Append`: the events join the action this session already has for the stream, if it has
     * one. An [expectedVersion] is checked before they do, so a refused call leaves the session as it was.
     */
    private fun appendTo(id: UUID, events: Array<out Any>, expectedVersion: Long? = null): StreamAction {
        session.assertWritable()
        assertAppendable()
        storage.assertGuidIdentity()
        storage.assertStreamId(id)
        val existing = find { it.id() == id }
        val starting = expectedVersion?.let { startingVersion(it, existing, events) }
        val action = existing?.addEvents(wrap(events)) ?: track(StreamAction.append(storage.registry, id, *events))
        return if (starting == null) action else action.expectedVersionOnServer(starting)
    }

    private fun appendTo(key: String, events: Array<out Any>, expectedVersion: Long? = null): StreamAction {
        session.assertWritable()
        assertAppendable()
        storage.assertStringIdentity()
        storage.assertStreamKey(key)
        val existing = find { it.key() == key }
        val starting = expectedVersion?.let { startingVersion(it, existing, events) }
        val action = existing?.addEvents(wrap(events)) ?: track(StreamAction.append(storage.registry, key, *events))
        return if (starting == null) action else action.expectedVersionOnServer(starting)
    }

    // ---- appending at an expected version ----

    override fun appendExpectingVersion(streamId: UUID, expectedVersion: Long, vararg events: Any): StreamAction =
        appendTo(streamId, events, expectedVersion)
    override fun appendExpectingVersion(streamId: UUID, expectedVersion: Long, events: Iterable<*>): StreamAction =
        appendTo(streamId, arrayOf(events), expectedVersion)
    override fun appendExpectingVersion(streamKey: String, expectedVersion: Long, vararg events: Any): StreamAction =
        appendTo(streamKey, events, expectedVersion)
    override fun appendExpectingVersion(streamKey: String, expectedVersion: Long, events: Iterable<*>): StreamAction =
        appendTo(streamKey, arrayOf(events), expectedVersion)

    override fun appendExpectingVersion(streamId: Any, expectedVersion: Long, vararg events: Any): StreamAction =
        appendToNamed(streamId, events, expectedVersion)
    override fun appendExpectingVersion(streamId: Any, expectedVersion: Long, events: Iterable<*>): StreamAction =
        appendToNamed(streamId, arrayOf(events), expectedVersion)

    /**
     * JasperFx's `expectedStartingVersion`: the caller names the version the stream is to be at after the append,
     * so the version the server must be at is that less the events the session has for the stream, this call's
     * included. The answer is JasperFx's for every call it accepts.
     *
     * **The check comes before the events join the action, where JasperFx's comes after** (the lead's call on #43,
     * on a measurement): on Marten 10.7.0 a call refused here has left its events on the session's action with no
     * expected version, and the next save appends them unchecked. Here a refused call leaves the session as it was.
     */
    private fun startingVersion(expectedVersion: Long, existing: StreamAction?, events: Array<out Any>): Long {
        val starting = expectedVersion - (existing?.events()?.size ?: 0) - events.size
        require(starting >= 0) { "The expected version cannot be less than the number of events being appended" }
        return starting
    }

    // ---- appending at the version read now ----

    override fun appendOptimistic(streamId: UUID, vararg events: Any): StreamAction = appendAtVersionRead(streamId, events, false)
    override fun appendOptimistic(streamId: UUID, events: Iterable<*>): StreamAction = appendAtVersionRead(streamId, arrayOf(events), false)
    override fun appendOptimistic(streamKey: String, vararg events: Any): StreamAction = appendAtVersionRead(streamKey, events, false)
    override fun appendOptimistic(streamKey: String, events: Iterable<*>): StreamAction = appendAtVersionRead(streamKey, arrayOf(events), false)

    override fun appendExclusive(streamId: UUID, vararg events: Any): StreamAction = appendAtVersionRead(streamId, events, true)
    override fun appendExclusive(streamId: UUID, events: Iterable<*>): StreamAction = appendAtVersionRead(streamId, arrayOf(events), true)
    override fun appendExclusive(streamKey: String, vararg events: Any): StreamAction = appendAtVersionRead(streamKey, events, true)
    override fun appendExclusive(streamKey: String, events: Iterable<*>): StreamAction = appendAtVersionRead(streamKey, arrayOf(events), true)

    override fun appendOptimistic(streamId: Any, vararg events: Any): StreamAction = appendAtVersionReadNamed(streamId, events, false)
    override fun appendOptimistic(streamId: Any, events: Iterable<*>): StreamAction = appendAtVersionReadNamed(streamId, arrayOf(events), false)
    override fun appendExclusive(streamId: Any, vararg events: Any): StreamAction = appendAtVersionReadNamed(streamId, events, true)
    override fun appendExclusive(streamId: Any, events: Iterable<*>): StreamAction = appendAtVersionReadNamed(streamId, arrayOf(events), true)

    private fun appendAtVersionReadNamed(streamId: Any, events: Array<out Any>, exclusive: Boolean): StreamAction =
        when (val id = storage.streamIdOf(streamId)) {
            is UUID -> appendAtVersionRead(id, events, exclusive)
            else -> appendAtVersionRead(id as String, events, exclusive)
        }

    /** JasperFx's `AppendOptimistic` / `AppendExclusive`: the guards, the stream's version read now, then the append. */
    private fun appendAtVersionRead(id: UUID, events: Array<out Any>, exclusive: Boolean): StreamAction {
        session.assertWritable()
        assertAppendable()
        storage.assertGuidIdentity()
        storage.assertStreamId(id)
        val version = readVersionForAppend(id, null, exclusive)
        return appendTo(id, events).expectedVersionOnServer(version)
    }

    private fun appendAtVersionRead(key: String, events: Array<out Any>, exclusive: Boolean): StreamAction {
        session.assertWritable()
        assertAppendable()
        storage.assertStringIdentity()
        storage.assertStreamKey(key)
        val version = readVersionForAppend(null, key, exclusive)
        return appendTo(key, events).expectedVersionOnServer(version)
    }

    /**
     * Marten's `readVersionForAppendAsync`: the stream's version in one round trip, `for update` in a transaction
     * the session keeps when [exclusive]. A stream that is not stored (version 0) is refused; a read that timed
     * out, most likely waiting for a locked row, is `StreamLockedException`.
     */
    private fun readVersionForAppend(id: UUID?, key: String?, exclusive: Boolean): Long {
        val identity: Any = id ?: key!!
        storage.ensureStorage()
        val version = Capture(storage.streamVersion(id, key, session.tenantId, exclusive))
        try {
            // Marten's BeginTransactionAsync: the lock has to last until the save
            if (exclusive) core.lifetime.holdTransaction()
            core.batch.enlist(version)
            core.read()
        } catch (e: Throwable) {
            if (StreamLocks.maybeLocked(e)) throw StreamLockedException(identity, e)
            throw e
        }
        val stored = version.value ?: 0L
        if (stored == 0L) throw NonExistentStreamException(identity)
        return stored
    }

    private fun wrap(events: Array<out Any>): List<Event<*>> = events.map(storage.registry::buildEvent)

    private fun arrayOf(events: Iterable<*>): Array<Any> =
        events.map { it ?: throw NullPointerException("An event is null") }.toTypedArray()

    // ---- fetching for writing ----

    /** Every fetch of an aggregate, in [Fetches]. */
    val fetches: Fetches by lazy(LazyThreadSafetyMode.NONE) { Fetches(session, this) }

    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, id: UUID): EventStream<T> = fetches.forWriting(aggregateType, id, null, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamKey: String): EventStream<T> = fetches.forWriting(aggregateType, streamKey, null, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamId: Any): EventStream<T> = fetches.forWriting(aggregateType, streamId, null, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, id: UUID, expectedVersion: Long): EventStream<T> =
        fetches.forWriting(aggregateType, id, expectedVersion, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamKey: String, expectedVersion: Long): EventStream<T> =
        fetches.forWriting(aggregateType, streamKey, expectedVersion, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamId: Any, expectedVersion: Long): EventStream<T> =
        fetches.forWriting(aggregateType, streamId, expectedVersion, false)
    override fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, id: UUID): EventStream<T> = fetches.forWriting(aggregateType, id, null, true)
    override fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, streamKey: String): EventStream<T> =
        fetches.forWriting(aggregateType, streamKey, null, true)
    override fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, streamId: Any): EventStream<T> =
        fetches.forWriting(aggregateType, streamId, null, true)
    override fun <T : Any> fetchManyForWriting(aggregateType: Class<T>, streamIds: Collection<*>): List<EventStream<T>> =
        fetches.manyForWriting(aggregateType, streamIds)

    override fun <T : Any> fetchForWritingByTags(aggregateType: Class<T>, query: EventTagQuery): EventBoundary<T> {
        val fetch = BoundaryFetch(session, this, aggregateType, query)
        try {
            fetch.enlist(core.batch)
        } catch (e: Throwable) {
            core.batch.reset()
            throw e
        }
        core.read()
        return fetch.complete()
    }

    override fun <T : Any> fetchLatest(aggregateType: Class<T>, id: UUID): T? = fetches.fetchLatest(aggregateType, id)
    override fun <T : Any> fetchLatest(aggregateType: Class<T>, streamKey: String): T? = fetches.fetchLatest(aggregateType, streamKey)
    override fun <T : Any> fetchLatest(aggregateType: Class<T>, streamId: Any): T? = fetches.fetchLatest(aggregateType, streamId)
    override fun <T : Any> projectLatest(aggregateType: Class<T>, id: UUID): T? = fetches.projectLatest(aggregateType, id)
    override fun <T : Any> projectLatest(aggregateType: Class<T>, streamKey: String): T? = fetches.projectLatest(aggregateType, streamKey)
    override fun <T : Any> projectLatest(aggregateType: Class<T>, streamId: Any): T? = fetches.projectLatest(aggregateType, streamId)
    override fun <T : Any> projectLatestForCommit(aggregateType: Class<T>, id: UUID): T? = fetches.projectLatestForCommit(aggregateType, id)
    override fun <T : Any> projectLatestForCommit(aggregateType: Class<T>, streamKey: String): T? =
        fetches.projectLatestForCommit(aggregateType, streamKey)
    override fun <T : Any> projectLatestForCommit(aggregateType: Class<T>, streamId: Any): T? =
        fetches.projectLatestForCommit(aggregateType, streamId)

    override fun <T : Any> writeToAggregate(aggregateType: Class<T>, id: UUID, writing: Consumer<EventStream<T>>) =
        write(fetchForWriting(aggregateType, id), writing)
    override fun <T : Any> writeToAggregate(aggregateType: Class<T>, streamKey: String, writing: Consumer<EventStream<T>>) =
        write(fetchForWriting(aggregateType, streamKey), writing)
    override fun <T : Any> writeToAggregate(aggregateType: Class<T>, streamId: Any, writing: Consumer<EventStream<T>>) =
        write(fetchForWriting(aggregateType, streamId), writing)
    override fun <T : Any> writeToAggregate(aggregateType: Class<T>, id: UUID, expectedVersion: Long, writing: Consumer<EventStream<T>>) =
        write(fetchForWriting(aggregateType, id, expectedVersion), writing)
    override fun <T : Any> writeToAggregate(aggregateType: Class<T>, streamKey: String, expectedVersion: Long, writing: Consumer<EventStream<T>>) =
        write(fetchForWriting(aggregateType, streamKey, expectedVersion), writing)
    override fun <T : Any> writeToAggregate(aggregateType: Class<T>, streamId: Any, expectedVersion: Long, writing: Consumer<EventStream<T>>) =
        write(fetchForWriting(aggregateType, streamId, expectedVersion), writing)
    override fun <T : Any> writeExclusivelyToAggregate(aggregateType: Class<T>, id: UUID, writing: Consumer<EventStream<T>>) =
        write(fetchForExclusiveWriting(aggregateType, id), writing)
    override fun <T : Any> writeExclusivelyToAggregate(aggregateType: Class<T>, streamKey: String, writing: Consumer<EventStream<T>>) =
        write(fetchForExclusiveWriting(aggregateType, streamKey), writing)
    override fun <T : Any> writeExclusivelyToAggregate(aggregateType: Class<T>, streamId: Any, writing: Consumer<EventStream<T>>) =
        write(fetchForExclusiveWriting(aggregateType, streamId), writing)

    /** JasperFx's `WriteToAggregate`: the fetch, the application's code, and the save of everything the session has pending. */
    private fun <T : Any> write(stream: EventStream<T>, writing: Consumer<EventStream<T>>) {
        writing.accept(stream)
        session.saveChanges()
    }

    /** Where a boundary's appends go: this session's streams, of its tenant. */
    val boundaryStreams: TaggedEventBoundary.Streams = object : TaggedEventBoundary.Streams {
        override fun append(stream: Any, event: Event<*>): StreamAction =
            if (stream is UUID) appendTo(stream, arrayOf<Any>(event)) else appendTo(stream as String, arrayOf<Any>(event))

        override fun startStream(stream: Any, event: Event<*>): StreamAction =
            if (stream is UUID) start(null, stream, arrayOf<Any>(event)) else start(null, stream as String, arrayOf<Any>(event))
    }

    /** The stream [identity] of this session's tenant as the next save writes it, or null. */
    fun pendingStream(identity: Any): PendingStream? = core.streams?.firstOrNull { pending ->
        val action = pending.action
        (action.id() == identity || action.key() == identity) && (!storage.conjoined || action.tenantId() == session.tenantId)
    }

    fun pending(identity: Any): StreamAction? = pendingStream(identity)?.action

    /**
     * The action a handle that starts at [starting] appends to. Marten's `StartStream` of a fetch plan (marten#6094)
     * for version 0: a stream this session is already starting (an earlier fetch of the same new stream, or a
     * refused save being tried again) gets the same action, or the session would start it twice. Its
     * `AppendToStream` for any other: `Append(id)` with no event, which joins the action the session has.
     */
    fun actionForWriting(identity: Any, starting: Long): StreamAction {
        val kind = if (starting == 0L) StreamActionType.START else StreamActionType.APPEND
        val existing = pending(identity)
        if (existing != null && (kind == StreamActionType.APPEND || existing.actionType() == StreamActionType.START)) return existing
        return track(if (identity is UUID) StreamAction(identity, kind) else StreamAction(identity as String, kind))
    }

    /** For [SessionEventStream]: an event as the registry wraps it. */
    fun wrap(event: Any): Event<*> = storage.registry.buildEvent(event)

    /**
     * The command pipeline's append (#8): [events] that are JSON already, under the type names their decider gave
     * them, to the Guid stream [streamId], with [expectedVersion] as the version the stream must be at, or null
     * for no check. It is written by the same statement as any other append of the save.
     */
    fun appendSerialized(streamId: UUID, events: List<NewEvent>, expectedVersion: Long?): StreamAction {
        session.assertWritable()
        assertAppendable()
        storage.assertGuidIdentity()
        storage.assertStreamId(streamId)
        val action = track(StreamAction(streamId, StreamActionType.APPEND))
        if (expectedVersion != null) action.expectedVersionOnServer(expectedVersion)
        for (i in events.indices) {
            val event = events[i]
            action.addEvent(storage.tagSerialized(Event.of(SerializedEventBody(event.json)).eventTypeName(event.type)))
        }
        return action
    }

    /** Whether [action] is one this session will write at its next save. */
    fun isPending(action: StreamAction): Boolean = core.streams?.any { it.action === action } == true

    /** For [SessionEventStream.tryFastForwardVersion]: write [action] at the next save. */
    fun resume(action: StreamAction) { track(action) }

    /** Marten's `TryFindStream`: the stream of that identity, of this session's tenant where events are per tenant. */
    private inline fun find(matches: (StreamAction) -> Boolean): StreamAction? {
        val streams = core.streams ?: return null
        for (pending in streams) {
            val action = pending.action
            if (matches(action) && (!storage.conjoined || action.tenantId() == session.tenantId)) return action
        }
        return null
    }

    private fun track(action: StreamAction): StreamAction {
        action.tenantId(session.tenantId)
        (core.streams ?: ArrayList<PendingStream>().also { core.streams = it }).add(PendingStream(action, session))
        return action
    }

    companion object {
        /** Event operations before every other one, in the order they were queued: Marten writes a save's events first. */
        val EVENTS_FIRST: Comparator<StorageOperation> = Comparator { a, b ->
            (if (a is EventOperation) 0 else 1) - (if (b is EventOperation) 0 else 1)
        }

        /**
         * Marten's `QuickEventAppender.registerOperationsForStreams`: for the streams of [core] that have events, the
         * lock statement when there are several, then the version checks of the handles that appended nothing and
         * asked for one, then each stream prepared (its tenant, its timestamps, the session's metadata, the versions
         * where they are known) and its append. Returns whether anything was
         * queued. A stream that fails to prepare leaves nothing of this save's event operations behind.
         */
        fun queue(core: SessionCore, unitOfWork: UnitOfWork): Boolean {
            val pending = core.streams ?: return false
            var writing: ArrayList<PendingStream>? = null
            var asserting: ArrayList<PendingStream>? = null
            for (stream in pending) {
                val action = stream.action
                if (action.events().isNotEmpty()) (writing ?: ArrayList<PendingStream>().also { writing = it }).add(stream)
                else if (action.alwaysEnforceConsistency() && action.expectedVersionOnServer() != null) {
                    (asserting ?: ArrayList<PendingStream>().also { asserting = it }).add(stream)
                }
            }
            Fetches.assertPinnedVersions(pending)
            if (writing == null && asserting == null) return false
            val streams: List<PendingStream> = writing ?: emptyList()
            val storage = core.store.events
            storage.ensureStorage()
            try {
                storage.lockOperation(streams.map { it.action }, unitOfWork)?.let(unitOfWork::add)
                // a handle that appended nothing and asked for its version to be checked: Marten's AssertStreamVersion
                asserting?.forEach { unitOfWork.add(storage.assertVersionOperation(it.action)) }
                val tagWrites = storage.tags?.writes()
                for (stream in streams) {
                    val action = stream.action
                    // A save that failed left its events with the sequence numbers it drew, which were rolled back
                    // and have their tombstones (#43). This save draws new ones, so a number no answer of this
                    // save set is never taken for one it drew.
                    for (event in action.events()) event.sequence(0L)
                    action.prepareEvents(action.expectedVersionOnServer() ?: 0L, storage.registry, null, stream.session.metadataContext)
                    storage.addAppendOperations(action, unitOfWork, tagWrites)
                }
                // the snapshots of the inline projections, written after the events by the same composite
                InlineProjections.apply(core, streams)
                // the tags as the projections left them, and then the version of each (#51)
                // boundaries are a condition on an append: a save that writes no event checks none
                tagWrites?.queue(unitOfWork, if (streams.isEmpty()) emptyList() else core.boundaries?.assertAll() ?: emptyList())
            } catch (e: Throwable) {
                unqueue(core, unitOfWork)
                throw e
            }
            return true
        }

        /**
         * Take this save's event operations out again, and everything its inline projections queued: they are
         * built anew, from the streams, at the next save. A document a projection put into a session's identity map
         * goes too, so the next save reads the stored one and applies the events to it once.
         */
        fun unqueue(core: SessionCore, unitOfWork: UnitOfWork) {
            val projected = core.takeProjected()
            unitOfWork.removeIf { operation ->
                if (operation is EventOperation) return@removeIf true
                if (projected == null || operation !in projected) return@removeIf false
                (operation as? DocumentOperation)?.let { it.session.forgetProjected(it.documentType, it.id!!) }
                true
            }
        }
    }
}

/**
 * The handle a fetch for writing returns: Marten's `EventStream<T>`, over the session's `StreamAction` for the
 * stream. The starting version is the action's expected version, which the save hands to `mt_quick_append_events`.
 */
internal class SessionEventStream<T : Any>(
    private val owner: SessionEvents,
    action: StreamAction,
    private val aggregate: T?,
) : EventStream<T> {
    /** What the session writes for this handle; a new one after [tryFastForwardVersion]. */
    var action: StreamAction = action
        private set

    override fun aggregate(): T? = aggregate
    override fun startingVersion(): Long = action.expectedVersionOnServer() ?: 0L
    override fun currentVersion(): Long = startingVersion() + action.events().size
    override fun id(): UUID? = action.id()
    override fun key(): String? = action.key()
    override fun events(): List<EventEnvelope<*>> = action.events()

    override fun appendOne(event: Any) {
        owner.assertAppendable()
        action.addEvent(owner.wrap(event))
    }

    override fun appendMany(vararg events: Any) {
        for (event in events) appendOne(event)
    }

    override fun appendMany(events: Iterable<*>) {
        for (event in events) appendOne(event ?: throw NullPointerException("An event is null"))
    }

    override fun alwaysEnforceConsistency(): Boolean = action.alwaysEnforceConsistency()

    override fun alwaysEnforceConsistency(value: Boolean) {
        action.alwaysEnforceConsistency(value)
    }

    /** Marten's `TryFastForwardVersion`: nothing while the action is still to be saved; after it, a new one at its version. */
    override fun tryFastForwardVersion() {
        if (owner.isPending(action)) return
        action = action.fastForward()
        owner.resume(action)
    }

    override fun toString(): String = "EventStream(${action.key() ?: action.id()}, from ${startingVersion()}, ${action.events().size} pending)"
}
