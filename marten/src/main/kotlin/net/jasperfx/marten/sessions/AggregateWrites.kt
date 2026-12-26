package net.jasperfx.marten.sessions

import net.jasperfx.events.Event
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.fetching.AggregateCacheKey
import net.jasperfx.events.fetching.AggregateWriteBaseline
import net.jasperfx.events.fetching.AggregateWriteCache
import net.jasperfx.events.fetching.AggregateWriteCacheSession
import net.jasperfx.events.fetching.RecentlyUsedAggregateWriteCache
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.EventStorage
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StorageOperation
import java.sql.ResultSet
import java.util.UUID

/**
 * A store's aggregate write cache (#48): the types that opted in with `events.cacheAggregatesForWriting`, and the one
 * cache they share, the application's or one of the store's own. JasperFx's `AggregateWriteCacheOptions.ResolveCache`.
 */
internal class AggregateWriteCaching(private val options: StoreOptions) {
    private val cache: AggregateWriteCache? =
        if (options.events.cachedAggregateTypes.isEmpty()) null
        else options.events.aggregateWriteCache ?: RecentlyUsedAggregateWriteCache(options.events.aggregateWriteCacheSizeLimit)

    /**
     * What this store calls its database in a key. The store's name is what Marten uses. Two stores may have one name
     * and be handed one cache, so the key also says which store it is of: an aggregate never crosses from one database,
     * or one schema, to another.
     */
    @Volatile
    private var databaseIdentifier: String = identifier()

    private fun identifier() = options.storeName + "/" + UUID.randomUUID()

    /** The cache for aggregates of [type], or null for a type that did not opt in. */
    fun cacheFor(type: Class<*>): AggregateWriteCache? =
        if (cache != null && type in options.events.cachedAggregateTypes) cache else null

    /** JasperFx's `AggregateCacheKey` of a stream of [tenantId], which is part of the key under every tenancy. */
    fun keyFor(type: Class<*>, tenantId: String, identity: Any): AggregateCacheKey =
        AggregateCacheKey(type, databaseIdentifier, tenantId, identity)

    /**
     * The store emptied its event tables or its documents. A stream started again under an id it had could reach the
     * version of an aggregate cached before, which would then be taken for its own, so every key changes and the old
     * entries are never asked for again.
     */
    fun forgetEverything() {
        if (cache != null) databaseIdentifier = identifier()
    }
}

/**
 * What a session owes the aggregate write cache: Marten's `DocumentSessionBase.AggregateWriteCache`, shared by a session
 * and the sessions it opened for other tenants, because they share one unit of work and one commit.
 *
 * A fetch for writing takes its starting point here ([take]) and registers the aggregate it hands out. Nothing reaches
 * the cache until a save has committed ([committed]). A save that failed, or an `ejectAllPendingChanges`, drops what was
 * owed ([discard]).
 *
 * **Once an aggregate is in the cache the session lets go of it.** Another session may be handed that instance from then
 * on and apply its events to it, so this one no longer answers a read from it, nor applies a later save's events to it.
 * Marten 10.7.0 keeps it in the session's identity map.
 */
internal class AggregateWrites(private val caching: AggregateWriteCaching) {
    private var registered: LinkedHashMap<AggregateCacheKey, Registration>? = null
    private val owed = object : AggregateWriteCacheSession() {
        override fun onPublished(key: AggregateCacheKey, aggregate: Any) {
            registered?.get(key)?.letGo(aggregate)
        }
    }

    private class Registration(
        val type: Class<*>, val session: SessionImpl, val identity: Any,
        /** The id of the document an inline projection keeps, which the save itself moves on; null for a live aggregate. */
        val documentId: Any?,
    ) {
        /** Whether one id is an aggregate of each tenant, as it is where the events are. */
        val conjoined: Boolean get() = session.core.store.options.events.tenancyStyle == TenancyStyle.CONJOINED

        fun letGo(aggregate: Any) {
            (session.events as SessionEvents).fetches.forget(type, identity)
            if (documentId == null) return
            val held = session.trackedDocumentsFor(type) ?: return
            if (held[documentId] === aggregate) held.remove(documentId)
        }
    }

    /** What the cache holds for the stream, which is then no longer in it. */
    fun <T : Any> take(type: Class<T>, cache: AggregateWriteCache, session: SessionImpl, identity: Any): AggregateWriteBaseline<T> =
        owed.takeBaseline(type, cache, caching.keyFor(type, session.tenantId, identity))

    /** Owe the cache [aggregate], which is at [version] of its stream. A second fetch of the stream replaces the first. */
    fun <T : Any> register(
        baseline: AggregateWriteBaseline<T>, aggregate: T?, version: Long, type: Class<T>, session: SessionImpl, identity: Any, documentId: Any?,
    ) {
        if (aggregate == null || version <= 0L) return
        owed.register(baseline, aggregate, version)
        (registered ?: LinkedHashMap<AggregateCacheKey, Registration>().also { registered = it })[
            caching.keyFor(type, session.tenantId, identity)] = Registration(type, session, identity, documentId)
    }

    /** The instance registered for this stream is about to have events applied that its version does not count. */
    fun discard(type: Class<*>, session: SessionImpl, identity: Any) = owed.discard(caching.keyFor(type, session.tenantId, identity))

    fun discard() {
        registered = null
        owed.discard()
    }

    /** A save wrote [streams] and [operations] in a transaction that has committed. */
    fun committed(streams: List<PendingStream>, operations: List<StorageOperation>) {
        val all = registered ?: return
        for ((key, registration) in all) if (registration.documentId != null) advance(key, registration, streams, operations)
        flush()
    }

    /** Write back what is owed: the aggregates of this session are as the database has them. */
    fun flush() {
        if (registered == null) return
        owed.flush()
        registered = null
    }

    /**
     * Marten's `AdvanceAfterCommit`. For a snapshot whose stream was appended to, what goes to the cache is the instance
     * the inline projection stored, at the stream's new version. Exactly one candidate, or nothing: an aggregate that was
     * deleted, or stored twice, is not cached. Neither is one the application stored itself with no event to show for it.
     */
    private fun advance(key: AggregateCacheKey, of: Registration, streams: List<PendingStream>, operations: List<StorageOperation>) {
        var written = false
        var stored: Any? = null
        for (operation in operations) {
            if (operation !is DocumentOperation || operation.id != of.documentId) continue
            if (!operation.documentType.isAssignableFrom(of.type) && !of.type.isAssignableFrom(operation.documentType)) continue
            // another tenant's document with the same id
            if (of.conjoined && operation.session !== of.session) continue
            if (written && stored !== operation.document) return owed.discard(key)
            written = true
            stored = operation.document
        }
        val events = streams.firstOrNull { it.session === of.session && (it.action.id() ?: it.action.key()) == of.identity }?.action?.events()
        when {
            events.isNullOrEmpty() -> if (written) owed.discard(key) // nothing written: still exactly what was fetched
            stored == null || !owed.advance(key, stored, events[events.size - 1].version()) -> owed.discard(key)
        }
    }
}

/** The events a fetch read, and the version of the aggregate they are applied to: 0 for a whole stream, applied to nothing. */
internal class EventsAfter(val floor: Long, val events: List<Event<*>>)

/**
 * The events of a stream after the version of a cached aggregate, or all of them when the stream says that the aggregate
 * cannot be gone on from: Marten 10.7.0's `writeCachedEventsStatement`. The database decides, in the statement that
 * reads the events, so the two cannot disagree, and a fetch never needs a second round trip:
 *
 *     with floor as (select case when <usable> then ? else 0 end as version)
 *     select <the event columns>, floor.version
 *     from floor left outer join mt_events as d
 *       on d.stream_id = ? and d.version > floor.version and d.is_archived = FALSE and d.is_skipped = FALSE [and d.tenant_id = ?]
 *     order by d.seq_id
 *
 * Usable: the stream is stored, is not archived, and is at the cached version or has an event past it that is not
 * archived. A stream behind the cached aggregate (a restored database) is not, nor one whose later events were
 * archived. Without events the left join still gives one row, so the floor always comes back.
 */
internal class EventsAfterCached(
    private val storage: EventStorage, private val identity: Any, private val tenantId: String, private val cachedVersion: Long,
) : QueryHandler<EventsAfter> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("with floor as (select case when exists (select 1 from ").appendIdentifier(storage.streamsTable).append(" as s where s.id = ")
        builder.identity()
        if (storage.conjoined) builder.append(" and s.tenant_id = ").appendParameter(tenantId)
        builder.append(" and s.is_archived = FALSE and s.version >= ").appendParameter(cachedVersion)
        builder.append(" and (s.version = ").appendParameter(cachedVersion)
        builder.append(" or exists (select 1 from ").appendIdentifier(storage.eventsTable).append(" as e where e.stream_id = ")
        builder.identity()
        if (storage.conjoined) builder.append(" and e.tenant_id = ").appendParameter(tenantId)
        builder.append(" and e.version > ").appendParameter(cachedVersion).append(" and e.is_archived = FALSE))) then ").appendParameter(cachedVersion)
        builder.append(" else 0 end as version) select ")
        storage.appendEventColumns(builder).append(", floor.version from floor left outer join ")
        builder.appendIdentifier(storage.eventsTable).append(" as d on d.stream_id = ")
        builder.identity()
        builder.append(" and d.version > floor.version and d.is_archived = FALSE and d.is_skipped = FALSE")
        if (storage.conjoined) builder.append(" and d.tenant_id = ").appendParameter(tenantId)
        builder.append(" order by d.seq_id")
    }

    private fun CommandBuilder.identity() {
        if (identity is UUID) appendParameter(identity) else appendParameter(identity as String)
    }

    override fun handle(rs: ResultSet, index: Int): EventsAfter {
        var floor = 0L
        val events = ArrayList<Event<*>>()
        while (rs.next()) {
            floor = rs.getLong(EventStorage.EVENT_COLUMN_COUNT + 1)
            // no event: the floor alone
            if (rs.getObject(1) != null) events.add(storage.readEvent(rs))
        }
        return EventsAfter(floor, events)
    }
}

/**
 * The load of a snapshot by its id, which gives no row while its stream is at the version of the cached aggregate:
 * Marten 10.7.0's ` and not exists (…)` on the load a fetch sends beside the stream's version.
 */
internal class SnapshotUnlessCached<T : Any>(
    documents: DocumentStorage<T>, documentId: Any, session: SessionImpl,
    private val storage: EventStorage, private val identity: Any, private val cachedVersion: Long,
) : QueryHandler<T> {
    private val tenantId = session.tenantId
    private val load: QueryHandler<T> = documents.loadHandler(documentId, session)

    override fun configureCommand(builder: CommandBuilder) {
        load.configureCommand(builder)
        builder.append(" and not exists (select 1 from ").appendIdentifier(storage.streamsTable).append(" as s where s.id = ")
        if (identity is UUID) builder.appendParameter(identity) else builder.appendParameter(identity as String)
        if (storage.conjoined) builder.append(" and s.tenant_id = ").appendParameter(tenantId)
        builder.append(" and s.version = ").appendParameter(cachedVersion).append(")")
    }

    override fun handle(rs: ResultSet, index: Int): T? = load.handle(rs, index)
}
