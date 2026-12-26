package net.jasperfx.marten.sessions

import net.jasperfx.ConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventStream
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamActionType
import net.jasperfx.events.StreamLockedException
import net.jasperfx.events.daemon.AggregationScope
import net.jasperfx.events.fetching.AggregateWriteBaseline
import net.jasperfx.marten.events.EventStorage
import net.jasperfx.marten.events.InvalidStreamOperationException
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.marten.storage.NpgsqlMoments
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.SessionTransactionUnusableException
import net.jasperfx.weasel.SqlStates
import org.postgresql.util.PSQLException
import java.net.SocketTimeoutException
import java.sql.SQLException
import java.util.UUID

/**
 * The aggregates a session fetches (#8, #48): Marten's fetch plans, `FetchForWriting`, `FetchManyForWriting`,
 * `FetchLatest`, `ProjectLatest` and `ProjectLatestForCommit`, for one session and its tenant.
 *
 * Every fetch is a [WritingFetch] or a [LatestFetch]: what it sends is enlisted in a batch, and what it answers is
 * completed from what the batch read. A call on the session, several streams at once and a session's own batch differ
 * only in what else shares the round trip, so each kind of fetch is answered in one place.
 */
internal class Fetches(private val session: SessionImpl, private val events: SessionEvents) {
    private val core: SessionCore get() = session.core
    private val storage: EventStorage get() = core.store.events

    /**
     * The handles this session fetched for writing of aggregates built live, by aggregate type and stream: Marten's
     * `StoreDocumentInItemMap(id, stream)`, with `events.useIdentityMapForAggregates` on (the default). A
     * `fetchLatest` of such a stream applies the handle's own events to its aggregate and reads nothing.
     */
    private var handles: HashMap<HandleKey, SessionEventStream<*>>? = null

    private data class HandleKey(val type: Class<*>, val identity: Any)

    fun remember(type: Class<*>, identity: Any, handle: SessionEventStream<*>) {
        (handles ?: HashMap<HandleKey, SessionEventStream<*>>().also { handles = it })[HandleKey(type, identity)] = handle
    }

    /** The handle's aggregate is in the write cache now, where another session may take it: read the stream from here on. */
    fun forget(type: Class<*>, identity: Any) { handles?.remove(HandleKey(type, identity)) }

    /**
     * A savepoint was rolled back, and took back the events of some handles: read those streams from here on. A handle
     * the session still has to save keeps its events, so it stays.
     */
    fun forgetRolledBack() { handles?.values?.removeIf { !events.isPending(it.action) } }

    /** The instance fetched for writing is about to hold events its version does not count: it is not for the write cache. */
    private fun changing(type: Class<*>, identity: Any) { core.aggregateWrites?.discard(type, session, identity) }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> remembered(type: Class<T>, identity: Any): SessionEventStream<T>? =
        handles?.get(HandleKey(type, identity)) as SessionEventStream<T>?

    fun <T : Any> writing(type: Class<T>, streamId: Any, expected: Long?, exclusive: Boolean): WritingFetch<T> =
        WritingFetch(session, events, this, type, storage.aggregateStreamIdOf(type, streamId), expected, exclusive)

    fun <T : Any> latest(type: Class<T>, streamId: Any): LatestFetch<T> =
        LatestFetch(session, type, storage.aggregateStreamIdOf(type, streamId))

    // ---- fetching for writing ----

    /** One stream, in one round trip. */
    fun <T : Any> forWriting(type: Class<T>, streamId: Any, expected: Long?, exclusive: Boolean): EventStream<T> {
        val fetch = writing(type, streamId, expected, exclusive)
        try {
            fetch.enlist(core.batch)
            core.read()
            return fetch.complete()
        } catch (e: ConcurrencyException) {
            throw e
        } catch (e: Throwable) {
            core.batch.reset() // nothing of a fetch that failed goes with the session's next read
            // Marten's two tests: the read timed out, most likely waiting for a locked row, or the session's
            // transaction had already failed
            if (StreamLocks.maybeLocked(e)) throw StreamLockedException(fetch.identity, e)
            throw e
        }
    }

    /**
     * Several streams of one aggregate type in one round trip, a handle for each in the order asked: Marten's
     * `FetchManyForWriting`. An identity given twice is refused, because two handles on one stream would race each
     * other's expected version.
     */
    fun <T : Any> manyForWriting(type: Class<T>, streamIds: Collection<*>): List<EventStream<T>> {
        session.assertWritable()
        val fetches = ArrayList<WritingFetch<T>>()
        val asked = HashSet<Any>()
        for (given in streamIds) {
            val streamId = given ?: throw IllegalArgumentException(
                "fetchManyForWriting was given a null id at position ${fetches.size}. Drop the null ids before fetching.")
            val fetch = writing(type, streamId, null, false)
            require(asked.add(fetch.identity)) {
                "fetchManyForWriting was given the stream identity '${fetch.identity}' more than once. Each stream can be " +
                    "fetched for writing once per call, because two handles on one stream would race each other's expected version."
            }
            fetches.add(fetch)
        }
        if (fetches.isEmpty()) return emptyList()
        try {
            for (fetch in fetches) fetch.enlist(core.batch)
        } catch (e: Throwable) {
            core.batch.reset()
            throw e
        }
        core.read()
        return fetches.map { it.complete() }
    }

    // ---- fetching the latest ----

    /**
     * The aggregate as the committed events and the events of this session's own handle leave it: Marten's
     * `FetchForReading`. After a live fetch for writing of the stream the handle's events are applied to the
     * handle's aggregate, and nothing is read. That changes a mutable aggregate in place, so the handle is then
     * forgotten, and the next call reads the stream.
     */
    fun <T : Any> fetchLatest(type: Class<T>, streamId: Any): T? {
        core.assertOpen()
        val fetch = latest(type, streamId)
        if (!fetch.inline && core.store.options.events.useIdentityMapForAggregates) {
            val handle = remembered(type, fetch.identity)
            if (handle != null) {
                val starting = handle.aggregate()
                val appended = handle.action.events()
                if (appended.isNotEmpty()) changing(type, fetch.identity)
                val aggregate = storage.aggregate(type, fetch.identity, appended, session.projectionSession, starting)
                if (starting != null && appended.isNotEmpty()) handles?.remove(HandleKey(type, fetch.identity))
                return aggregate
            }
        }
        return read(fetch)
    }

    private fun <T : Any> read(fetch: LatestFetch<T>): T? {
        fetch.enlist(core.batch)
        if (core.batch.size > 0) core.read()
        return fetch.complete()
    }

    /**
     * [fetchLatest], then the events this session has pending for the stream: Marten's `ProjectLatest`. Nothing is
     * kept: a snapshot the events were applied to leaves the session's identity map, or the save's inline
     * projection would apply them to it again.
     */
    fun <T : Any> projectLatest(type: Class<T>, streamId: Any): T? {
        core.assertOpen()
        val identity = storage.aggregateStreamIdOf(type, streamId)
        val handle = remembered(type, identity)
        val latest = fetchLatest(type, identity)
        val pending = events.pending(identity) ?: return latest
        if (pending.events().isEmpty()) return latest
        val inline = isInline(core, type)
        // the read above has already applied the handle's own events
        if (!inline && handle != null && handle.action === pending && core.store.options.events.useIdentityMapForAggregates) return latest
        changing(type, identity)
        val projected = storage.aggregate(type, identity, pending.events(), session.projectionSession, latest)
        if (inline) {
            val documents = core.store.documents.storageFor(type)
            session.ejectAggregateFromIdentityMap(documents.identityType, documents.streamIdentityKey(identity))
        }
        return projected
    }

    /**
     * [projectLatest] with the pending events given their versions, timestamps and session metadata first, which
     * the save keeps: Marten's `ProjectLatestForCommit`. The aggregate is the one the save writes.
     */
    fun <T : Any> projectLatestForCommit(type: Class<T>, streamId: Any): T? {
        session.assertWritable()
        val identity = storage.aggregateStreamIdOf(type, streamId)
        latest(type, identity) // refuses the other identity's id before an event is touched
        events.pendingStream(identity)?.let(::prepareAsTheSaveWill)
        return projectLatest(type, identity)
    }

    private fun prepareAsTheSaveWill(pending: PendingStream) {
        val action = pending.action
        if (action.events().isEmpty()) return
        check(storage.settings.appendMode != EventAppendMode.QUICK) {
            "projectLatestForCommit() cannot be used with EventAppendMode.QUICK, where the database assigns each event's " +
                "timestamp when the session commits. Use EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, or projectLatest() if " +
                "the event metadata is not needed."
        }
        val version = pending.versionForCommit() ?: throw IllegalStateException(
            "projectLatestForCommit() cannot know the versions of the events pending for stream '${action.key() ?: action.id()}' until " +
                "the session commits. Use fetchForWriting(), startStream(), or appendExpectingVersion().")
        action.prepareEvents(version, storage.registry, null, pending.session.metadataContext)
        pending.pinnedVersion = version
        for (event in action.events()) event.timestamp(NpgsqlMoments.stored(event.timestamp()))
    }

    companion object {
        /**
         * Whether [type] is read as the document an inline projection keeps, and not folded from its stream. Marten's
         * order of the plans (`AsyncFetchPlanner`): the inline plan is asked first and takes an inline projection of
         * either scope; the subject of any other multi-stream projection is no stream's aggregate, and is refused.
         */
        fun isInline(core: SessionCore, type: Class<*>): Boolean {
            val projection = core.store.options.projections.aggregateFor(type) ?: return false
            if (projection.lifecycle() == ProjectionLifecycle.INLINE) return true
            check(projection.scope() != AggregationScope.MULTI_STREAM) {
                "The aggregate type ${type.name} is the subject of a multi-stream projection and cannot be used with fetchForWriting"
            }
            return false
        }

        /**
         * Marten's `AssertVersionsPinnedForCommitAreUnchanged`: an aggregate [projectLatestForCommit] returned
         * matches the save only while the stream is still written at the version it was built for.
         */
        fun assertPinnedVersions(streams: List<PendingStream>) {
            for (pending in streams) {
                val pinned = pending.pinnedVersion ?: continue
                val version = pending.versionForCommit()
                if (version == pinned) continue
                throw InvalidStreamOperationException(
                    "The expected version of stream '${pending.action.key() ?: pending.action.id()}' changed from $pinned to $version after " +
                        "projectLatestForCommit(), by fetching it for writing again or appending with a new expected version, so the " +
                        "aggregate it returned no longer matches this commit. Call projectLatestForCommit() again after the last " +
                        "change to the stream.")
            }
        }

        /** The version the save hands to the append for this stream: 0 for a start, null when nobody named one. */
        private fun PendingStream.versionForCommit(): Long? =
            if (action.actionType() == StreamActionType.START) 0L else action.expectedVersionOnServer()
    }
}

/**
 * One fetch of one stream for writing: Marten's fetch plans for writing, two statements in the round trip they
 * share with whatever else is in the batch: the stream's version (`for update` when [exclusive]) and what the
 * aggregate is built from.
 *
 * - **Live** (`FetchLivePlan`), for a type with no inline projection: the stream's events, applied in order.
 *   The handle starts at the stream's version, or at the version of the last event read when that is higher
 *   (the two statements are two snapshots at read committed).
 * - **Inline** (`FetchInlinedPlan`), for a type an inline projection keeps as a document: the document, loaded
 *   by id. With `events.useIdentityMapForAggregates` (the default) the session keeps an identity map for the
 *   type from here on, lightweight or not, and holds the document: the save's inline projection applies the
 *   new events to that instance and reads nothing.
 *
 * A type that opted in to the aggregate write cache (`events.cacheAggregatesForWriting`) goes on from the aggregate the
 * cache held, when it held one: a live one reads the events after the cached version only, an inline one is not loaded
 * while its stream is at the cached version. The stream's version is read from the database all the same, and whether
 * the cached aggregate can be used is decided there too, so a fetch is one round trip whatever the cache held (Marten
 * 10.7.0 takes a second one for a single stream whose entry turns out to be of no use).
 *
 * An [expected] version other than the stream's fails in [complete], with Marten's message. A stream that is not
 * stored gives a handle at version 0 with no aggregate, which starts the stream when it is saved.
 */
internal class WritingFetch<T : Any>(
    private val session: SessionImpl,
    private val events: SessionEvents,
    private val fetches: Fetches,
    private val type: Class<T>,
    /** The stream's `UUID` or `String` key. */
    val identity: Any,
    private val expected: Long?,
    val exclusive: Boolean,
) {
    private val core: SessionCore = session.core
    private val storage: EventStorage = core.store.events
    private val id: UUID? = identity as? UUID
    private val key: String? = identity as? String

    private var version: Capture<Long>? = null
    private var replayed: Capture<List<Event<*>>>? = null
    private var snapshot: SnapshotRead<T>? = null
    private var after: Capture<EventsAfter>? = null
    private var baseline: AggregateWriteBaseline<T> = AggregateWriteBaseline.uncached()

    init {
        session.assertWritable()
        if (id != null) {
            storage.assertGuidIdentity()
            storage.assertStreamId(id)
        } else {
            storage.assertStringIdentity()
            storage.assertStreamKey(key!!)
        }
    }

    /** Add this fetch's two statements to [batch], creating the tables they read at their first use. */
    fun enlist(batch: BatchedQuery) {
        storage.ensureStorage()
        val inline = if (Fetches.isInline(core, type)) SnapshotRead(session, type, identity) else null
        snapshot = inline
        batch.enlist(Capture(storage.streamVersion(id, key, session.tenantId, exclusive)).also { version = it })
        val cached = takeBaseline(inline)
        when {
            inline != null -> inline.enlist(batch, cached)
            cached.hasAggregate() ->
                batch.enlist(Capture(EventsAfterCached(storage, identity, session.tenantId, cached.version())).also { after = it })
            else -> batch.enlist(Capture(storage.streamEvents(id, key, session.tenantId)).also { replayed = it })
        }
        // Marten's BeginTransactionAsync: the lock the first statement takes has to last until the save
        if (exclusive) core.lifetime.holdTransaction()
    }

    /** What the write cache holds for the stream. An instance this session holds already is the one it goes on with. */
    private fun takeBaseline(inline: SnapshotRead<T>?): AggregateWriteBaseline<T> {
        val cache = core.store.aggregateWriteCaching.cacheFor(type)
        baseline = if (cache == null || inline?.isHeld == true) AggregateWriteBaseline.uncached()
        else (core.aggregateWrites ?: AggregateWrites(core.store.aggregateWriteCaching).also { core.aggregateWrites = it })
            .take(type, cache, session, identity)
        return baseline
    }

    /**
     * The handle, once the batch has run. **The one place a fetch for writing is answered,** whichever call it came
     * from, so the store's observer is told here, where Marten calls `RecordEventsReplayed`: past the check of the
     * expected version and before the events are applied.
     */
    fun complete(): EventStream<T> {
        val stored = version!!.value ?: 0L
        if (expected != null && expected != stored) {
            throw ConcurrencyException("Expected the existing version to be $expected, but was $stored", type, identity)
        }
        val inline = snapshot
        val aggregate: T?
        val starting: Long
        if (inline != null) {
            // Marten's 0, always: the snapshot is at the stream's version, loaded or cached
            core.store.options.observer.fetchedForWriting(type, INLINE_PLAN, 0)
            // an instance held by now was not loaded by this fetch, and how current it is nobody has checked
            if (inline.isHeld) baseline = AggregateWriteBaseline.uncached()
            aggregate = inline.complete(if (baseline.version() == stored) baseline.aggregate() else null)
            starting = stored
            core.aggregateWrites?.register(baseline, aggregate, stored, type, session, identity, inline.documentId)
        } else {
            val delta = after?.value
            val read = delta?.events ?: replayed?.value ?: emptyList()
            core.store.options.observer.fetchedForWriting(type, LIVE_PLAN, read.size)
            val from = if (delta != null && delta.floor == baseline.version()) baseline.aggregate() else null
            aggregate = storage.aggregate(type, identity, read, session.projectionSession, from)
            // Marten's completeStream: an append that committed between the two statements is in the events
            val reached = if (read.isEmpty()) stored else maxOf(stored, read[read.size - 1].version())
            starting = if (expected == null) reached else stored
            core.aggregateWrites?.register(baseline, aggregate, reached, type, session, identity, null)
        }
        val action: StreamAction = events.actionForWriting(identity, starting)
        action.aggregateType(type)
        action.expectedVersionOnServer(starting)
        val handle = SessionEventStream(events, action, aggregate)
        if (inline == null && core.store.options.events.useIdentityMapForAggregates) fetches.remember(type, identity, handle)
        return handle
    }

    private companion object {
        /** Marten's `OpenTelemetryOptions.LivePlan` and `InlinePlan`: how a fetch built its aggregate. */
        const val LIVE_PLAN = "Live"
        const val INLINE_PLAN = "Inline"
    }
}

/**
 * One read of the latest aggregate of a stream, from the stream's committed events (live) or as the document an
 * inline projection keeps: Marten's `BuildQueryHandler(session, id)`. One statement, or none where the session holds
 * the document.
 */
internal class LatestFetch<T : Any>(private val session: SessionImpl, private val type: Class<T>, val identity: Any) {
    private val storage: EventStorage = session.core.store.events
    val inline: Boolean = Fetches.isInline(session.core, type)
    private var events: Capture<List<Event<*>>>? = null
    private var snapshot: SnapshotRead<T>? = null

    init {
        if (identity is UUID) storage.assertGuidIdentity() else storage.assertStringIdentity()
    }

    fun enlist(batch: BatchedQuery) {
        storage.ensureStorage()
        if (inline) {
            val read = SnapshotRead(session, type, identity)
            snapshot = read
            if (read.heldAggregate() == null) read.enlist(batch)
        } else {
            batch.enlist(Capture(storage.streamEvents(identity as? UUID, identity as? String, session.tenantId)).also { events = it })
        }
    }

    fun complete(): T? {
        val read = snapshot
        if (read != null) return read.complete()
        return storage.aggregate(type, identity, events!!.value ?: emptyList(), session.projectionSession)
    }
}

/** The load by id of the snapshot an inline projection keeps for a stream, through the session's identity map. */
private class SnapshotRead<T : Any>(private val session: SessionImpl, private val type: Class<T>, private val streamId: Any) {
    private val core: SessionCore = session.core
    private val documents: DocumentStorage<T> = core.store.documents.storageFor(type)
    val documentId: Any = documents.streamIdentityKey(streamId)
    private val mapped: Boolean = core.store.options.events.useIdentityMapForAggregates && !session.isReadOnly
    private var load: Capture<T>? = null

    init {
        if (mapped) session.useIdentityMapFor(type)
    }

    /** The document this session holds, which answers a read with no round trip while the aggregate identity map is on. */
    fun heldAggregate(): T? = if (mapped) held() else null

    /** True when the session holds the document, by an earlier fetch, load or store. */
    val isHeld: Boolean get() = held() != null

    // as a load by id in a session that tracks the type: the instance the session holds is the document
    private fun held(): T? = session.trackedDocumentsFor(type)?.get(documentId)?.takeIf(type::isInstance)?.let(type::cast)

    /** The load, which leaves the document out while the stream is at the version of the aggregate in [cached]. */
    fun enlist(batch: BatchedQuery, cached: AggregateWriteBaseline<T>? = null) {
        val handler: QueryHandler<T> =
            if (cached == null || !cached.hasAggregate()) documents.loadHandler(documentId, session)
            else SnapshotUnlessCached(documents, documentId, session, core.store.events, streamId, cached.version())
        batch.enlist(Capture(handler).also { load = it })
    }

    /** The document: the one this session holds, or [cached], or the one that was loaded. */
    fun complete(cached: T? = null): T? {
        held()?.let { return it }
        val loaded = cached ?: load?.value ?: return null
        session.trackedDocumentsFor(type)?.put(documentId, loaded)
        if (core.listeners.isNotEmpty()) core.documentLoaded(documentId, loaded)
        return loaded
    }
}

/** Which failures of a read say that it waited for a stream another transaction holds locked. */
internal object StreamLocks {
    /** Marten's two tests: the read timed out, or the session's transaction had already failed. */
    fun maybeLocked(e: Throwable): Boolean = firstCause(e) {
        it is SessionTransactionUnusableException || it is SocketTimeoutException ||
            (it is SQLException && (it.sqlState == SqlStates.QUERY_CANCELED || it.sqlState == SqlStates.IN_FAILED_TRANSACTION))
    } != null

    /**
     * True when the server says that the statement it cancelled was waiting for a row of `mt_streams`: the error's
     * context is `while locking tuple (0,1) in relation "mt_streams"`, and from PostgreSQL 19 on `waiting for … on
     * tuple …` for a second waiter too. The driver does not say which statement of a batch failed, so this is how a
     * wait for a stream is told from a slow query beside it.
     */
    fun waitedForARow(e: Throwable): Boolean {
        val context = (firstCause(e) { it is PSQLException } as PSQLException?)?.serverErrorMessage?.where ?: return false
        return context.contains("mt_streams") || context.contains(" on tuple ")
    }

    private inline fun firstCause(e: Throwable, matches: (Throwable) -> Boolean): Throwable? {
        var cause: Throwable? = e
        var depth = 0
        while (cause != null && depth++ < 16) {
            if (matches(cause)) return cause
            cause = cause.cause
        }
        return null
    }
}
