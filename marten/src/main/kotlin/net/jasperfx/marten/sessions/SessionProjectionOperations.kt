package net.jasperfx.marten.sessions

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventStorePosition
import net.jasperfx.events.MessageSink
import net.jasperfx.events.StreamAction
import net.jasperfx.events.daemon.AggregationScope
import net.jasperfx.events.daemon.ProjectionStorage
import net.jasperfx.marten.DocumentOperations
import net.jasperfx.marten.events.ProjectionOperations
import net.jasperfx.marten.events.SingleStreamSource
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.projections.flattened.FlatTable
import net.jasperfx.projections.flattened.FlatTableOperations
import net.jasperfx.projections.flattened.FlatTableStatement

/**
 * [session] as an inline projection sees it (#50): what Marten's `DocumentSessionBase` is as an `IStorageOperations`.
 * Everything is the session's own call, so a projection's writes are in the save's unit of work like any other.
 */
internal class SessionProjectionOperations(private val session: SessionImpl) : ProjectionOperations, FlatTableOperations, DocumentOperations by session {
    override fun <T : Any> load(type: Class<T>, id: Any): T? = session.load(type, id)

    override fun forTenant(tenantId: String): ProjectionOperations = (session.forTenant(tenantId) as SessionImpl).projectionOperations

    override fun close() {}

    /** Marten's `FetchProjectionStorageAsync`: the document's storage for [tenantId], in this unit of work. */
    override fun <S : Any?, ID : Any?> fetchProjectionStorage(documentType: Class<S>, tenantId: String): ProjectionStorage<S, ID> {
        @Suppress("UNCHECKED_CAST")
        val type = documentType as Class<Any>
        val owner = session.forTenant(tenantId) as SessionImpl
        @Suppress("UNCHECKED_CAST")
        return SessionProjectionStorage<Any, Any>(owner, type, session.core.store.documents.storageFor(type)) as ProjectionStorage<S, ID>
    }

    /** Marten 10's default, and not a setting of the store yet. */
    override fun enableSideEffectsOnInlineProjections(): Boolean = true

    /** Marten's `NulloMessageOutbox`, what a store has until an outbox is part of it: a message published goes nowhere. */
    override fun messageSink(): MessageSink = NoMessages

    /** One statement of the session's unit of work, behind the events that gave it (#50). */
    override fun queueFlatTableStatement(table: FlatTable, eventType: Class<*>, statement: FlatTableStatement) =
        session.queueOperation(session.core.store.database.flatTables.operationFor(table, eventType, statement))

    override fun lastAppendedPosition(): EventStorePosition? = null

    fun applySnapshots(source: SingleStreamSource, streams: List<StreamAction>) {
        val pending = session.core.streams?.filter { it.action in streams } ?: return
        InlineProjections.snapshots(session.core, listOf(source), pending)
    }

    override fun toString(): String = "ProjectionOperations($session)"

    private object NoMessages : MessageSink {
        override fun publish(message: Any?, tenantId: String?) {}
    }
}

/**
 * The document storage of one projected type for one tenant: Marten's `ProjectionStorage<TDoc, TId>`. A write is an
 * upsert or a delete of the real document storage, in the session's unit of work, at revision 0: the row's revision
 * goes up by one each time, as for any document that names none.
 */
internal class SessionProjectionStorage<S : Any, ID : Any>(
    private val session: SessionImpl,
    private val type: Class<S>,
    private val storage: DocumentStorage<S>,
) : ProjectionStorage<S, ID> {
    override fun tenantId(): String = session.tenantId

    /** A session is one thread's. */
    override fun isThreadSafe(): Boolean = false

    override fun setIdentity(document: S, identity: ID) = storage.setIdentity(document, storage.identityKey(identity))

    @Suppress("UNCHECKED_CAST")
    override fun identity(document: S): ID = storage.identity(document) as ID

    override fun loadMany(identities: Collection<ID>): Map<ID, S> {
        if (identities.isEmpty()) return emptyMap()
        val asked = HashMap<Any, ID>(identities.size * 2)
        for (id in identities) asked[storage.identityKey(id)] = id
        val found = LinkedHashMap<ID, S>()
        for (document in session.loadProjected(type, storage, identities)) asked[storage.identity(document)]?.let { found[it] = document }
        return found
    }

    override fun load(id: ID): S? = session.loadProjected(type, storage, listOf(id)).firstOrNull()

    override fun store(snapshot: S) = write(storage.identity(snapshot), snapshot)

    override fun store(snapshot: S, id: ID, tenantId: String) {
        val key = storage.identityKey(id)
        storage.setIdentity(snapshot, key)
        write(key, snapshot)
    }

    private fun write(key: Any, snapshot: S) {
        // JasperFx's TrySetVersion for this scope: the sequence of the last event, which a save knows only when the
        // server has answered. So the document holds 0, as Marten's does, and mt_version its own revision
        session.core.store.events.stampVersion(type, snapshot, 0L)
        session.storeProjected(type, storage, key, snapshot)
    }

    override fun delete(identity: ID) = session.deleteProjected(type, storage, storage.identityKey(identity))
    override fun delete(identity: ID, tenantId: String) = delete(identity)

    override fun hardDelete(snapshot: S) = session.hardDeleteProjected(type, storage, storage.identity(snapshot))
    override fun hardDelete(snapshot: S, tenantId: String) = hardDelete(snapshot)
    override fun hardDeleteById(identity: ID) = session.hardDeleteProjected(type, storage, storage.identityKey(identity))

    override fun unDelete(snapshot: S) = session.queueOperation(storage.unDelete(storage.identity(snapshot), session))
    override fun unDelete(snapshot: S, tenantId: String) = unDelete(snapshot)

    // The daemon's two writes: a document at the event's own version or sequence, and the archiving of a stream
    override fun storeProjection(aggregate: S, lastEvent: EventEnvelope<*>?, scope: AggregationScope): Unit = throw notBuilt("storeProjection")
    override fun archiveStream(sliceId: ID, tenantId: String): Unit = throw notBuilt("archiveStream")

    private fun notBuilt(call: String) = UnsupportedOperationException(
        "$call is what a projection that runs asynchronously calls, and this is the storage of an inline one: asynchronous projections are not built yet")

    override fun toString(): String = "ProjectionStorage(${type.name}, tenant=${session.tenantId})"
}
