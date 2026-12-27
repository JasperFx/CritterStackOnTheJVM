package net.jasperfx.marten.sessions

import net.jasperfx.marten.events.ReplacedAttempts
import net.jasperfx.marten.events.WriteTagVersions
import net.jasperfx.marten.events.PendingBoundaries
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.documents.PatchExpression
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventStream
import net.jasperfx.events.StreamLockedException
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamState
import net.jasperfx.events.tags.EventBoundary
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.events.BatchEvents
import net.jasperfx.marten.events.EventStoreOperations
import net.jasperfx.marten.BatchQueryPlan
import net.jasperfx.marten.QueryPlan
import net.jasperfx.marten.AdvancedSql
import net.jasperfx.marten.storage.DocumentPatch
import net.jasperfx.documents.DocumentDeletion
import net.jasperfx.documents.DocumentSaveListener
import net.jasperfx.events.MetadataContext
import net.jasperfx.marten.BatchResult
import net.jasperfx.marten.ChangeSet
import net.jasperfx.marten.ConcurrencyChecks
import net.jasperfx.marten.DocumentMetadata
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.PendingChanges
import net.jasperfx.marten.QueryBatch
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.storage.AfterCommit
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.marten.storage.StorageSession
import net.jasperfx.marten.storage.VersionTracker
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.ScalarReader
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.function.Consumer
import java.util.stream.Stream

/** How a pending document write is reported in a [ChangeSet]. */
internal enum class ChangeKind { INSERTED, UPDATED, DELETED }

/**
 * A storage's operation with the document it writes, so that `eject` can find it and a [ChangeSet] can report it.
 * Everything else is the storage's operation, unchanged.
 */
internal class DocumentOperation(
    val documentType: Class<*>,
    /** The document written or deleted; null for a deletion by id. */
    val document: Any?,
    /** The document's id, as its member holds it. Null only for the internal store of a spike-era operation. */
    val id: Any?,
    val kind: ChangeKind,
    val inner: StorageOperation,
    /** The session that queued it: its identity map holds the document. */
    val session: SessionImpl,
) : StorageOperation by inner

/** A deletion in a [ChangeSet]: the type and the id, never the document. */
internal class Deletion(private val type: Class<*>, private val identity: Any) : DocumentDeletion {
    override fun documentType(): Class<*> = type
    override fun id(): Any = identity
    override fun toString(): String = "Deletion(${type.name}, $identity)"
}

/**
 * `queueSqlCommand`: one statement the application wrote, its values bound in order. Marten's `ExecuteSqlStorageOperation`.
 */
internal class SqlCommandOperation(private val sql: BoundSql) : StorageOperation {
    override fun configureCommand(builder: CommandBuilder) = sql.appendTo(builder)

    override fun toString(): String = sql.text

    companion object {
        /** Marten's rule: one statement per call. A trailing semicolon is dropped, another one is refused. */
        fun statement(sql: String): String {
            val trimmed = sql.trim().trimEnd(';').trimEnd()
            require(trimmed.isNotEmpty()) { "The SQL command is empty" }
            require(!trimmed.contains(';')) {
                "You must specify one SQL command at a time, because a session sends its work as one batch. This holds more than one: $sql"
            }
            return trimmed
        }
    }
}

/** A handler that keeps what the handler it wraps returned, so a read needs no future. */
internal class Capture<T>(private val inner: QueryHandler<T>) : QueryHandler<T> {
    var value: T? = null
    override fun configureCommand(builder: CommandBuilder) = inner.configureCommand(builder)
    override val statementCount: Int get() = inner.statementCount
    override fun handle(rs: ResultSet, index: Int): T? {
        val result = inner.handle(rs, index)
        value = result
        return result
    }
}

/** A snapshot of a unit of work: what is pending, or what was just committed. */
internal class ChangeSetSnapshot(operations: List<StorageOperation>, streams: List<StreamAction>, private val store: DocumentStore) : PendingChanges {
    private val all: List<StorageOperation> = ArrayList(operations)
    private val actions: List<StreamAction> = Collections.unmodifiableList(ArrayList(streams))

    override fun streams(): List<StreamAction> = actions

    override fun events(): List<EventEnvelope<*>> {
        if (actions.isEmpty()) return emptyList()
        val events = ArrayList<EventEnvelope<*>>()
        for (action in actions) for (event in action.events()) events.add(store.events.withData(event))
        return Collections.unmodifiableList(events)
    }

    override fun operations(): List<StorageOperation> =
        Collections.unmodifiableList(all.map { if (it is DocumentOperation) it.inner else it })

    override fun inserted(): List<Any> = documents(ChangeKind.INSERTED)
    override fun updated(): List<Any> = documents(ChangeKind.UPDATED)
    override fun deleted(): List<DocumentDeletion> =
        all.filter { it is DocumentOperation && it.kind == ChangeKind.DELETED }.map { Deletion((it as DocumentOperation).documentType, it.id!!) }
    /** Marten's `HasOutstandingWork`: an operation, events to append, or a version a stream handle asked the save to check. */
    override fun hasOutstandingWork(): Boolean = all.isNotEmpty() ||
        actions.any { it.events().isNotEmpty() || (it.alwaysEnforceConsistency() && it.expectedVersionOnServer() != null) }

    override fun operationsFor(documentType: Class<*>): List<StorageOperation> =
        all.filter { it is DocumentOperation && it.documentType == documentType }.map { (it as DocumentOperation).inner }

    private fun documents(kind: ChangeKind): List<Any> =
        all.filter { it is DocumentOperation && it.kind == kind }.map { (it as DocumentOperation).document!! }
}

/** One instance per document id, by document type: the identity map of one session and one tenant. */
internal class IdentityMap {
    private val byType = HashMap<Class<*>, HashMap<Any, Any>>()

    fun of(type: Class<*>): HashMap<Any, Any> = byType.getOrPut(type) { HashMap() }
    fun find(type: Class<*>): HashMap<Any, Any>? = byType[type]
    fun remove(type: Class<*>) { byType.remove(type) }
    fun clear() = byType.clear()
}

/** What a session and the sessions it opened for other tenants share: Marten's `NestedTenantSessionState` and its parent. */
internal class SessionCore(
    val store: DocumentStore,
    val options: SessionOptions,
    val tracking: DocumentTracking,
    val lifetime: SessionLifetime,
) {
    var requestCount = 0

    /**
     * True while the before-save listeners of a save run. The save's events were prepared before them, so an event
     * appended now would be lost or written unprepared: [SessionEvents] refuses it.
     */
    var eventsPrepared = false

    /** True while the inline projections of a save run ([InlineProjections]): an event appended by one would be lost, and is refused. */
    var projecting = false

    // What the inline projections of the save under way queued, whatever it is: a failed save takes it out again.
    private var projected: List<StorageOperation>? = null

    /** Run [projections], and remember every operation they queue, through whichever session or call, even when they fail. */
    inline fun projecting(projections: () -> Unit) {
        val before = pendingOperations().size
        projecting = true
        try {
            projections()
        } finally {
            projecting = false
            rememberProjected(before)
        }
    }

    fun rememberProjected(from: Int) {
        val operations = pendingOperations()
        if (operations.size > from) projected = ArrayList(operations.subList(from, operations.size))
    }

    fun forgetProjected() { projected = null }

    /** What [projecting] remembered, by instance, and forget it; null when the projections queued nothing. */
    fun takeProjected(): Set<StorageOperation>? {
        val operations = projected ?: return null
        projected = null
        return Collections.newSetFromMap(java.util.IdentityHashMap<StorageOperation, Boolean>(operations.size)).also { it.addAll(operations) }
    }

    var closed = false

    /** Why the session takes no more writes, or null: set once a [JoinedSession]'s last save is sent. */
    var sealedBecause: String? = null
    var correlationId: String? = store.options.correlationSource.correlationId()
    var causationId: String? = store.options.correlationSource.causationId()
    var lastModifiedBy: String? = null
    var headers: HashMap<String, Any?>? = null

    /** Document types that keep an identity map whatever the tracking: `useIdentityMapFor`. */
    var identityTypes: HashSet<Class<*>>? = null

    /** One session per other tenant, opened on demand and kept. */
    var nested: HashMap<String, SessionImpl>? = null

    val listeners: MutableList<DocumentSessionListener> = ArrayList<DocumentSessionListener>(
        store.options.listeners.size + options.listeners.size,
    ).also { it.addAll(store.options.listeners); it.addAll(options.listeners) }

    private var unitOfWorkField: UnitOfWork? = null

    /** True once a queued write has something to do after its commit ([AfterCommit]): saves without one never look. */
    var hasAfterCommitWork: Boolean = false
    private var batchField: BatchedQuery? = null

    /** The session's unit of work, created at the first write: a session that only reads never has one. */
    val unitOfWork: UnitOfWork
        get() = unitOfWorkField ?: UnitOfWork(cache = store.compositeCache).also {
            unitOfWorkField = it
            it.onAttemptReplaced = Consumer { failure -> attemptReplaced(failure) }
        }

    /** The attempts at the current save the store's retry rules replaced (#54); null while there were none. */
    private var replacedAttempts: ReplacedAttempts? = null

    private fun attemptReplaced(failure: Throwable) {
        if (streams.isNullOrEmpty()) return
        val attempts = replacedAttempts ?: ReplacedAttempts(store.tombstones).also { replacedAttempts = it }
        attempts.replaced(pendingStreams(), failure)
    }

    /** The replaced attempts of the save that has just ended, which its successor knows nothing of. */
    fun takeReplacedAttempts(): ReplacedAttempts? = replacedAttempts?.also { replacedAttempts = null }

    /** The streams this session writes at its next save (#8), in the order they were started or appended to: Marten's `WorkTracker.Streams`. */
    var streams: ArrayList<PendingStream>? = null

    private fun hasPendingEvents(): Boolean {
        val pending = streams ?: return false
        for (i in pending.indices) {
            val action = pending[i].action
            // Marten's HasOutstandingWork: events to append, or a version a stream handle asked the save to check
            if (action.events().isNotEmpty() || (action.alwaysEnforceConsistency() && action.expectedVersionOnServer() != null)) return true
        }
        return false
    }

    val hasPendingWork: Boolean get() = unitOfWorkField?.isEmpty == false || hasPendingEvents()

    fun pendingStreams(): List<StreamAction> = streams?.map { it.action } ?: emptyList()

    /** The session's own batch for `load` and `loadMany`, reused: a session reads one thing at a time. */
    val batch: BatchedQuery get() = batchField ?: lifetime.newBatch().also { batchField = it }

    fun pendingOperations(): List<StorageOperation> = unitOfWorkField?.operations ?: emptyList()

    fun discardPendingWork() { unitOfWorkField?.reset(); streams?.clear(); projected = null; aggregateWrites?.discard(); boundaries?.ejected() }

    /** The boundaries this session read by their tags (#51), for the save that appends to check; null while it read none. */
    var boundaries: PendingBoundaries? = null

    /** What this session owes the aggregate write cache (#48); null while no type it fetched for writing opted in. */
    var aggregateWrites: AggregateWrites? = null

    /**
     * A save that had nothing to write, or whose write has committed: what was fetched goes to the cache. Inside a
     * transaction that is still open nobody can say that yet, and it is dropped: Marten's `publishAggregateWrites`.
     */
    fun publishAggregateWrites() {
        val writes = aggregateWrites ?: return
        if (lifetime.transactionIsOpen) writes.discard() else writes.flush()
    }

    /** A save that wrote nothing: what was fetched goes to the cache, and the unit of work a boundary was read for is over. */
    fun nothingToSave() {
        boundaries?.clear()
        publishAggregateWrites()
    }

    /**
     * [failure] of a save, and for a boundary that lost, where it moved: Marten reads it once the save's transaction is
     * over, on a connection of its own. In a transaction somebody else ends, that is the read of the transaction
     * itself, which nothing has aborted. A read that fails hides nothing: the conflict is then told without it.
     */
    fun describe(failure: Throwable, unitOfWork: UnitOfWork): Throwable {
        if (failure !is DcbConcurrencyException) return failure
        val conflict = unitOfWork.operations.firstNotNullOfOrNull { (it as? WriteTagVersions)?.conflict() } ?: return failure
        if (!conflict.isKnown) return failure
        return try {
            val batch = lifetime.newBatch()
            batch.enlist(conflict)
            if (lifetime.transactionIsOpen) lifetime.executeRead(batch) else batch.execute()
            conflict.describe()
        } catch (e: Exception) {
            failure.addSuppressed(e)
            failure
        }
    }

    fun assertOpen() = check(!closed) { "This session is closed" }

    /** The cursors of the streams this session has open (#41): closing the session closes them. */
    private var cursors: ArrayList<SessionCursor>? = null

    /** Remember [cursor] until it closes. */
    fun opened(cursor: SessionCursor): SessionCursor {
        val list = cursors ?: ArrayList<SessionCursor>().also { cursors = it }
        list.add(cursor)
        cursor.onClose = { closed -> cursors?.remove(closed) }
        return cursor
    }

    /** Close every stream still open, the first failure kept and the rest attached to it. */
    fun closeCursors() {
        val open = cursors ?: return
        cursors = null
        var failure: Throwable? = null
        for (cursor in open) {
            try { cursor.close() } catch (e: Throwable) { if (failure == null) failure = e else failure.addSuppressed(e) }
        }
        if (failure != null) throw failure
    }

    /** Marten's `DocumentLoaded`: a document read from the database, not one the identity map answered. */
    fun documentLoaded(id: Any, document: Any) {
        val all = listeners
        for (i in all.indices) all[i].documentLoaded(id, document)
    }

    /** Marten's `DocumentAddedForStorage`: a document handed to `store`, `insert` or `update`. */
    fun documentAdded(id: Any, document: Any) {
        val all = listeners
        for (i in all.indices) all[i].documentAddedForStorage(id, document)
    }

    /** One round trip for whatever is enlisted in the session's batch. */
    fun read() {
        val b = batch
        try {
            requestCount++
            lifetime.executeRead(b)
        } finally {
            b.reset()
        }
    }
}

/**
 * A session: [QuerySession] when opened read-only, [DocumentSession] otherwise. One class for both so that a
 * session for another tenant is the same thing as its parent; the store hands a read-only one out as [QuerySession].
 */
internal open class SessionImpl(
    val core: SessionCore,
    final override val tenantId: String,
    private val identityMap: IdentityMap,
    private val parent: SessionImpl?,
) : DocumentSession, StorageSession {
    /** The session this one was opened from with `forTenant`, or itself. */
    val root: SessionImpl get() = parent ?: this

    /** The Guid versions this session loaded and wrote for its tenant: Marten's `Versions`. */
    final override val versions: VersionTracker =
        if (parent == null) VersionTracker() else VersionTracker(parent.versions) { !core.store.documents.belongsToTenant(it) }

    /**
     * The identity map that holds [owner]'s documents, or its aggregates. A conjoined document belongs to its tenant
     * (marten#4801). One of a type with no tenant is the same document whichever tenant asks for it, so the sessions
     * a session opened with `forTenant` share the map of the session itself (marten#4947).
     */
    private fun identities(owner: Class<*>): IdentityMap =
        if (parent == null || core.store.documents.belongsToTenant(owner)) identityMap else parent.identityMap

    /**
     * What a projection's handler that asks for a session reads through (#46): this session, for its tenant, as
     * Marten hands a handler the `IQuerySession` the aggregation runs in. Made at the first aggregation that needs it.
     */
    val projectionSession: ProjectionSession by lazy(LazyThreadSafetyMode.NONE) { SessionProjectionSession(this) }

    /** What an inline projection other than a snapshot reads and writes through (#50): this session, without its save. */
    val projectionOperations: SessionProjectionOperations by lazy(LazyThreadSafetyMode.NONE) { SessionProjectionOperations(this) }

    final override val checksConcurrency: Boolean get() = core.options.concurrencyChecks == ConcurrencyChecks.ENABLED

    final override val store: DocumentStore get() = core.store
    final override val serializer: StoreSerializer get() = core.store.serializer
    final override val requestCount: Int get() = core.requestCount

    final override var correlationId: String?
        get() = core.correlationId
        set(value) { core.correlationId = value }

    final override var causationId: String?
        get() = core.causationId
        set(value) { core.causationId = value }

    final override var lastModifiedBy: String?
        get() = core.lastModifiedBy
        set(value) { core.lastModifiedBy = value }

    final override val headers: Map<String, Any?>
        get() = core.headers?.let { Collections.unmodifiableMap(it) } ?: emptyMap()

    final override fun setHeader(key: String, value: Any?) {
        (core.headers ?: HashMap<String, Any?>().also { core.headers = it })[key] = value
    }

    final override fun getHeader(key: String): Any? = core.headers?.get(key)

    final override val concurrencyChecks: ConcurrencyChecks get() = core.options.concurrencyChecks
    final override val listeners: MutableList<DocumentSessionListener> get() = core.listeners
    final override val pendingChanges: PendingChanges get() = ChangeSetSnapshot(core.pendingOperations(), core.pendingStreams(), core.store)

    /** The event store on this session (#8): Marten's `session.Events`. A query session's writes are refused at the call. */
    final override val events: EventStoreOperations by lazy(LazyThreadSafetyMode.NONE) { SessionEvents(this) }

    /** What this session contributes to the events it appends: JasperFx's `IMetadataContext`. */
    val metadataContext: MetadataContext by lazy(LazyThreadSafetyMode.NONE) {
        val metadata = core.store.options.events.metadata
        object : MetadataContext {
            override fun tenantId(): String = tenantId
            override fun causationId(): String? = core.causationId
            override fun correlationId(): String? = core.correlationId
            override fun currentUserName(): String? = core.lastModifiedBy
            override fun headers(): Map<String, Any?>? = core.headers
            override fun causationIdEnabled(): Boolean = metadata.causationIdEnabled
            override fun correlationIdEnabled(): Boolean = metadata.correlationIdEnabled
            override fun headersEnabled(): Boolean = metadata.headersEnabled
            override fun userNameEnabled(): Boolean = metadata.userNameEnabled
        }
    }

    // ---- reads ----

    /**
     * The identity map [type]'s documents live in, or null when the session keeps none for it. A sub-class of a
     * hierarchy shares the map of the hierarchy's own type: an id names one row of the shared table.
     */
    private fun trackedDocuments(type: Class<*>): HashMap<Any, Any>? {
        if (core.tracking != DocumentTracking.IDENTITY_ONLY && core.identityTypes == null) return null
        val owner = core.store.documents.identityTypeOf(type)
        val kept = core.tracking == DocumentTracking.IDENTITY_ONLY || core.identityTypes!!.let { owner in it || type in it }
        return if (kept) identities(owner).of(owner) else null
    }

    final override fun <T : Any> load(type: Class<T>, id: Any): T? {
        core.assertOpen()
        val storage = core.store.documents.storageFor(type)
        val key = storage.identityKey(id)
        val tracked = trackedDocuments(type)
        // the map's document for the id, unless it is of another class of the hierarchy: then the id is not a T's
        tracked?.get(key)?.let { return if (type.isInstance(it)) type.cast(it) else null }
        val capture = Capture(storage.loadHandler(key, this))
        core.batch.enlist(capture)
        core.read()
        val document = capture.value ?: return null
        tracked?.put(key, document)
        if (core.listeners.isNotEmpty()) core.documentLoaded(key, document)
        return document
    }

    final override fun <T : Any> loadMany(type: Class<T>, ids: Collection<*>): List<T> {
        core.assertOpen()
        val storage = core.store.documents.storageFor(type)
        val request = LoadManyRequest(type, storage, ids, trackedDocuments(type), core)
        val handler = request.handler(this) ?: return request.result()
        core.batch.enlist(handler)
        core.read()
        return request.result()
    }

    final override fun <T : Any> checkExists(type: Class<T>, id: Any): Boolean {
        core.assertOpen()
        val storage = core.store.documents.storageFor(type)
        return read(storage.existsHandler(storage.identityKey(id), this)) == true
    }

    final override fun versionFor(document: Any): UUID? {
        core.assertOpen()
        return versionOf(document)
    }

    final override fun metadataFor(document: Any): DocumentMetadata? {
        core.assertOpen()
        return metadataOf(document)
    }

    private fun <T : Any> metadataOf(document: T): DocumentMetadata? {
        val storage = core.store.documents.storageFor(document.javaClass)
        return read(storage.metadataHandler(storage.identity(document), this))
    }

    private fun <T : Any> versionOf(document: T): UUID? = core.store.documents.storageFor(document.javaClass).versionFor(document, this)

    /** Run one [handler] now, in one round trip: the command pipeline's load. */
    fun <T> read(handler: QueryHandler<T>): T? {
        core.assertOpen()
        val capture = Capture(handler)
        core.batch.enlist(capture)
        core.read()
        return capture.value
    }

    // ---- raw SQL (#41) ----

    /**
     * The handler of a query by SQL for [type]: Marten's `UserSuppliedQueryHandler`. A scalar type reads the first
     * column; a whole select reads it as JSON; anything else is a fragment behind the storage's own select, read
     * as a load reads its rows.
     */
    fun <T : Any> sqlHandler(type: Class<T>, sql: BoundSql): QueryHandler<List<T?>> {
        val whole = SqlShape.isWholeSelect(sql.text)
        val scalar = ScalarReader.of(type)
        if (scalar != null) {
            require(whole) {
                "A ${type.simpleName} is read from the first column of a whole select, and this SQL is a fragment, which only reads documents: ${sql.text}"
            }
            return SqlListHandler(null, sql) { rs -> scalar.read(rs, 1) }
        }
        if (whole) {
            val json = JsonElement(type, serializer)
            return SqlListHandler(null, sql) { rs -> json.fromColumns(rs, 1) }
        }
        val storage = core.store.documents.storageFor(type)
        val documents = DocumentElement(type, storage, this)
        return SqlListHandler(storage.selectAllSql, sql) { rs -> documents.fromSelected(rs) }
    }

    private fun <T : Any> sqlQuery(type: Class<T>, sql: BoundSql): List<T?> {
        core.assertOpen()
        return read(sqlHandler(type, sql)) ?: emptyList()
    }

    final override fun <T : Any> query(type: Class<T>, sql: String, vararg parameters: Any?): List<T?> = sqlQuery(type, BoundSql.of(sql, parameters))

    final override fun <T : Any> query(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): List<T?> =
        sqlQuery(type, BoundSql.of(placeholder, sql, parameters))

    final override fun <T : Any> query(type: Class<T>, sql: String, parameters: Map<String, *>): List<T?> = sqlQuery(type, BoundSql.of(sql, parameters))

    final override val advancedSql: AdvancedSql get() = AdvancedSqlImpl(this)

    /** The rows of [sql] through a cursor the session closes with itself. One round trip to open it. */
    fun <R> stream(sql: BoundSql, row: (ResultSet) -> R): Stream<R> {
        core.assertOpen()
        val builder = CommandBuilder()
        sql.appendTo(builder)
        core.requestCount++
        return streamOf(core.opened(core.lifetime.openCursor(builder)), row)
    }

    final override fun nextSequenceValue(sequenceName: String): Int = read(NextSequenceValue(sequenceName, asInt = true))!!.toInt()
    final override fun nextSequenceValue(sequenceName: DbObjectName): Int = nextSequenceValue(regclassText(sequenceName))
    final override fun nextSequenceValueAsLong(sequenceName: String): Long = read(NextSequenceValue(sequenceName, asInt = false))!!
    final override fun nextSequenceValueAsLong(sequenceName: DbObjectName): Long = nextSequenceValueAsLong(regclassText(sequenceName))

    /** The session's headers as the `headers` column takes them, or null when it has none. */
    final override fun headersJson(): String? {
        val headers = core.headers
        return if (headers.isNullOrEmpty()) null else serializer.toJson(headers)
    }

    final override fun createBatchQuery(): QueryBatch {
        core.assertOpen()
        return QueryBatchImpl(this)
    }

    final override fun <T> queryByPlan(plan: QueryPlan<T>): T {
        core.assertOpen()
        return plan.fetch(this)
    }

    /** For [QueryBatchImpl]: the identity map of [type], or null. */
    fun trackedDocumentsFor(type: Class<*>): HashMap<Any, Any>? = trackedDocuments(type)

    // ---- the aggregate identity map (fetch for writing) ----

    /**
     * The aggregate of [type] with [id] this session already holds, or null: Marten's `TryGetAggregateFromIdentityMap`.
     * Always null with `events.useIdentityMapForAggregates` off. It is the session's identity map, kept for aggregates
     * in a lightweight session too, so an identity session's `load` returns the same instance.
     */
    fun <T : Any> tryGetAggregateFromIdentityMap(type: Class<T>, id: Any): T? {
        if (!core.store.options.events.useIdentityMapForAggregates) return null
        return identities(type).find(type)?.get(id)?.let(type::cast)
    }

    /** Remember [aggregate] for the rest of the session: Marten's `StoreDocumentInItemMap`. */
    fun storeAggregateInIdentityMap(type: Class<*>, id: Any, aggregate: Any) {
        if (core.store.options.events.useIdentityMapForAggregates) identities(type).of(type)[id] = aggregate
    }

    /** Forget the aggregate of [type] with [id]: Marten's `EjectAggregateFromIdentityMap`. */
    fun ejectAggregateFromIdentityMap(type: Class<*>, id: Any) {
        identities(type).find(type)?.remove(id)
    }

    // ---- the snapshots of inline projections ----

    /**
     * Queue the write of [snapshot], the document of an inline projection: Marten's `ProjectionStorage.Store`. The
     * revision is 0, which the statement of a snapshot's mapping turns into the version of its stream.
     *
     * With `events.useIdentityMapForAggregates` (the default) the aggregate a fetch for writing left in the session
     * is forgotten, and the snapshot is handed to the session as a stored document is: a session that keeps an
     * identity map for the type now holds this instance, a lightweight one holds nothing, and the listeners hear
     * `documentAddedForStorage`. Without it a session that tracks the type forgets the document it had, which the
     * save is about to replace (marten#6106).
     */
    fun <T : Any> storeProjected(type: Class<T>, storage: DocumentStorage<T>, id: Any, snapshot: T) {
        core.unitOfWork.add(DocumentOperation(type, snapshot, id, ChangeKind.UPDATED, storage.upsert(snapshot, this, 0L), this))
        core.hasAfterCommitWork = true
        if (core.store.options.events.useIdentityMapForAggregates) {
            ejectAggregateFromIdentityMap(storage.identityType, id)
            trackedDocuments(type)?.put(id, snapshot)
            if (core.listeners.isNotEmpty()) core.documentAdded(id, snapshot)
        } else {
            trackedDocuments(type)?.remove(id)
        }
    }

    /**
     * A save that queued the write of the snapshot of [type] with [id] was refused: forget the instance the session
     * was handed, so that the next save applies its events to the stored snapshot and not to one that already has them.
     */
    fun forgetProjected(type: Class<*>, id: Any) {
        val owner = core.store.documents.identityTypeOf(type)
        identities(owner).find(owner)?.remove(id)
    }

    /**
     * The stored documents with [ids], for an inline projection: Marten's `ProjectionStorage.LoadManyAsync`. One round
     * trip, or none when there is nothing to read. With `events.useIdentityMapForAggregates` (the default) they are
     * read as `loadMany` reads them, and without it from the database whatever the session holds.
     */
    fun <T : Any> loadProjected(type: Class<T>, storage: DocumentStorage<T>, ids: Collection<*>): List<T> {
        val tracked = if (core.store.options.events.useIdentityMapForAggregates) trackedDocuments(type) else null
        val request = LoadManyRequest(type, storage, ids, tracked, core)
        val handler = request.handler(this) ?: return request.result()
        core.batch.enlist(handler)
        core.read()
        return request.result()
    }

    /** Queue the deletion of the snapshot with [id], which its projection ended: Marten's `ProjectionStorage.Delete`. */
    fun <T : Any> deleteProjected(type: Class<T>, storage: DocumentStorage<T>, id: Any) {
        core.unitOfWork.add(DocumentOperation(type, null, id, ChangeKind.DELETED, storage.delete(id, this), this))
        forget(storage, id)
    }

    /** Queue the removal of the row with [id], on a soft-deleted type too: Marten's `ProjectionStorage.HardDelete`. */
    fun <T : Any> hardDeleteProjected(type: Class<T>, storage: DocumentStorage<T>, id: Any) {
        core.unitOfWork.add(DocumentOperation(type, null, id, ChangeKind.DELETED, storage.hardDelete(id, this), this))
        forget(storage, id)
    }

    // ---- writes ----

    internal fun assertWritable() {
        core.assertOpen()
        core.sealedBecause?.let { throw IllegalStateException(it) }
        check(!isReadOnly) { "This is a query session: it cannot write" }
    }

    /** True for a session opened with `querySession`. */
    open val isReadOnly: Boolean get() = false

    /**
     * Queue an upsert of [document] and, where the session keeps an identity map for its type, make it the map's
     * instance for its id. The seam the public `store` of document storage builds on.
     */
    fun <T : Any> storeDocument(document: T) {
        assertWritable()
        val type = document.javaClass
        val storage = core.store.documents.storageFor(type)
        val id = storage.assignIdentity(document)
        added(type, document, id, ChangeKind.UPDATED, storage.upsert(document, this))
    }

    /** [storeDocument] at a numeric [revision] the caller names: `updateRevision` and `tryUpdateRevision`. */
    private fun <T : Any> storeAtRevision(document: T, revision: Long, ignoreConcurrencyViolation: Boolean) {
        assertWritable()
        val type = document.javaClass
        val storage = core.store.documents.storageFor(type)
        val id = storage.assignIdentity(document)
        added(type, document, id, ChangeKind.UPDATED, storage.upsert(document, this, revision, ignoreConcurrencyViolation))
    }

    private fun <T : Any> storeExpecting(document: T, version: UUID) {
        assertWritable()
        val type = document.javaClass
        val storage = core.store.documents.storageFor(type)
        val id = storage.assignIdentity(document)
        added(type, document, id, ChangeKind.UPDATED, storage.upsert(document, this, version))
    }

    final override fun nextId(documentType: Class<*>): Long {
        assertWritable()
        return core.store.documents.storageFor(documentType).nextNumericId(false)
    }

    final override fun nextIntId(documentType: Class<*>): Int {
        assertWritable()
        return core.store.documents.storageFor(documentType).nextNumericId(true).toInt()
    }

    final override fun updateExpectedVersion(document: Any, version: UUID) = storeExpecting(document, version)

    final override fun updateRevision(document: Any, revision: Long) = storeAtRevision(document, revision, false)

    final override fun tryUpdateRevision(document: Any, revision: Long) = storeAtRevision(document, revision, true)

    /** Queue [operation] for [document], make the document the identity map's instance for its id, and tell the listeners. */
    private fun added(type: Class<*>, document: Any, id: Any, kind: ChangeKind, operation: StorageOperation) {
        core.unitOfWork.add(DocumentOperation(type, document, id, kind, operation, this))
        if (operation is AfterCommit) core.hasAfterCommitWork = true
        trackedDocuments(type)?.put(id, document)
        if (core.listeners.isNotEmpty()) core.documentAdded(id, document)
    }

    private fun <T : Any> insertDocument(document: T) {
        val type = document.javaClass
        val storage = core.store.documents.storageFor(type)
        val id = storage.assignIdentity(document)
        added(type, document, id, ChangeKind.INSERTED, storage.insert(document, this))
    }

    private fun <T : Any> updateDocument(document: T) {
        val type = document.javaClass
        val storage = core.store.documents.storageFor(type)
        // an update never assigns: a document with no id is not stored, so there is nothing to update
        val id = storage.requireIdentity(document)
        added(type, document, id, ChangeKind.UPDATED, storage.update(document, this))
    }

    private fun document(candidate: Any?): Any = candidate ?: throw IllegalArgumentException("A document is null")

    final override fun store(vararg documents: Any) {
        assertWritable()
        for (document in documents) storeDocument(document)
    }

    final override fun store(documents: Collection<*>) {
        assertWritable()
        for (candidate in documents) storeDocument(document(candidate))
    }

    final override fun insert(vararg documents: Any) {
        assertWritable()
        for (document in documents) insertDocument(document)
    }

    final override fun insert(documents: Collection<*>) {
        assertWritable()
        for (candidate in documents) insertDocument(document(candidate))
    }

    final override fun update(vararg documents: Any) {
        assertWritable()
        for (document in documents) updateDocument(document)
    }

    final override fun update(documents: Collection<*>) {
        assertWritable()
        for (candidate in documents) updateDocument(document(candidate))
    }

    final override fun delete(document: Any) {
        assertWritable()
        deleteDocument(document, hard = false)
    }

    final override fun hardDelete(document: Any) {
        assertWritable()
        deleteDocument(document, hard = true)
    }

    private fun <T : Any> deleteDocument(document: T, hard: Boolean) {
        // the one mistake Kotlin and Java both let through: an id where the document belongs
        if (document is UUID || document is CharSequence || document is Number) throw IllegalArgumentException(
            "delete(document) takes the document, and was given a ${document.javaClass.simpleName}. To delete by id, name the type: " +
                "delete(Type.class, id), or delete<Type>(id) in Kotlin")
        val type = document.javaClass
        val storage = core.store.documents.storageFor(type)
        val id = storage.identity(document)
        val operation = if (hard) storage.hardDelete(id, this) else storage.delete(id, this)
        core.unitOfWork.add(DocumentOperation(type, document, id, ChangeKind.DELETED, operation, this))
        // a soft-deleted document says so from here on, as in Marten
        if (!hard) storage.deleting(document)
        forget(storage, id)
    }

    final override fun <T : Any> delete(type: Class<T>, id: Any) = deleteById(type, id, hard = false)

    final override fun <T : Any> hardDelete(type: Class<T>, id: Any) = deleteById(type, id, hard = true)

    private fun <T : Any> deleteById(type: Class<T>, id: Any, hard: Boolean) {
        assertWritable()
        val storage = core.store.documents.storageFor(type)
        val key = storage.identityKey(id)
        val operation = if (hard) storage.hardDelete(key, this) else storage.delete(key, this)
        core.unitOfWork.add(DocumentOperation(type, null, key, ChangeKind.DELETED, operation, this))
        forget(storage, key)
    }

    /** Drop the identity map's document and the version this session knows for [id]. */
    private fun forget(storage: DocumentStorage<*>, id: Any) {
        val owner = storage.identityType
        identities(owner).find(owner)?.remove(id)
        versions.clear(owner, id)
    }

    // ---- a savepoint rolled back (a session in a framework's transaction) ----

    /** The write [operation] queued is dropped: forget the document it entered into the identity map, and its version. */
    fun forgetWrite(operation: DocumentOperation) {
        val id = operation.id ?: return
        forget(core.store.documents.storageFor(operation.documentType), id)
    }

    /** Rows this session read or wrote are not what they were: forget every document and version it knows. */
    fun forgetEverything() {
        identityMap.clear()
        versions.clear()
    }

    /** The events of some streams went with a savepoint: no read is answered from their handles any more (#48). */
    fun forgetRolledBackEvents() = (events as SessionEvents).fetches.forgetRolledBack()

    final override fun <T : Any> patch(type: Class<T>, id: Any): PatchExpression<T> {
        assertWritable()
        val storage = core.store.documents.storageFor(type)
        // queued now, before it has an action, as Marten queues it: its place in the unit of work is this call's
        val patch = storage.patch(storage.identityKey(id), this)
        core.unitOfWork.add(patch)
        return patch
    }

    final override fun queueOperation(operation: StorageOperation) {
        assertWritable()
        core.unitOfWork.add(operation)
    }

    final override fun queueSqlCommand(sql: String, vararg parameters: Any?) {
        assertWritable()
        core.unitOfWork.add(SqlCommandOperation(BoundSql.of(SqlCommandOperation.statement(sql), parameters)))
    }

    final override fun queueSqlCommand(placeholder: Char, sql: String, vararg parameters: Any?) {
        assertWritable()
        core.unitOfWork.add(SqlCommandOperation(BoundSql.of(placeholder, SqlCommandOperation.statement(sql), parameters)))
    }

    final override fun eject(document: Any) {
        core.assertOpen()
        val type = document.javaClass
        val storage = core.store.documents.find(type)
        if (storage != null) forget(storage, storage.identity(document))
        if (core.hasPendingWork) core.unitOfWork.removeIf { it is DocumentOperation && it.document === document }
    }

    final override fun ejectAllOfType(type: Class<*>) {
        core.assertOpen()
        val documents = core.store.documents
        val owner = documents.identityTypeOf(type)
        if (owner == type) {
            identities(type).remove(type)
            versions.clearAll(type)
            // the pending writes of the type, and of the classes stored in its table
            if (core.hasPendingWork) core.unitOfWork.removeIf {
                it is DocumentOperation && (it.documentType == type || documents.identityTypeOf(it.documentType) == type)
            }
        } else {
            // a sub-class of a hierarchy: its documents share the hierarchy's map
            identities(owner).find(owner)?.values?.removeIf { type.isInstance(it) }
            if (core.hasPendingWork) core.unitOfWork.removeIf { it is DocumentOperation && it.documentType == type }
        }
    }

    final override fun ejectAllPendingChanges() {
        core.assertOpen()
        core.discardPendingWork()
    }

    final override fun useIdentityMapFor(type: Class<*>) {
        core.assertOpen()
        (core.identityTypes ?: HashSet<Class<*>>().also { core.identityTypes = it }).add(type)
    }

    final override fun addSaveListener(listener: DocumentSaveListener) {
        core.assertOpen()
        core.listeners.add(SaveListenerAdapter(listener))
    }

    /**
     * Marten's `SaveChangesAsync`: nothing pending, nothing done; the streams' statements and the inline
     * projections; the sort; the before-save listeners; the composite; the commit; the after-commit listeners with
     * what was written; a clean unit of work. A failure keeps the pending work, so the caller may eject from it and
     * save again. A before-save listener that appends events is refused, and the refusal fails the save: the save's
     * events are prepared by then. Marten 10.7.0 writes such an event unprepared when its stream is one of the save
     * (a timestamp of `-infinity`, no session metadata) and loses a stream the listener starts (measured,
     * `docs/marten/EVENTS.md`).
     *
     * The aggregates fetched for writing whose types opted in to the write cache go to it once the save has committed,
     * or had nothing to write, before the after-commit listeners; a save that failed drops them (#48).
     */
    final override fun saveChanges() {
        assertWritable()
        if (!core.hasPendingWork) return core.nothingToSave()
        val writes = core.aggregateWrites
        if (writes == null) return save()
        try {
            save()
        } catch (e: Throwable) {
            writes.discard() // a no-op when the save committed and a listener failed behind it
            throw e
        }
    }

    /**
     * What a save does before it builds its composite: the streams become statements, the operations are sorted and
     * the before-save listeners are told. Returns whether the save has events. The command pipeline's batch replay,
     * which sends the composite itself, calls it too.
     */
    internal fun prepareSave(): Boolean {
        val session = root
        val listeners = core.listeners
        val unitOfWork = core.unitOfWork
        // Marten's order (#8): the streams become statements and the inline projections run (ProcessEventsAsync),
        // the operations are sorted, and only then are the before-save listeners told, which see all of it pending
        val events = SessionEvents.queue(core, unitOfWork)
        // Marten's UnitOfWork.Sort: a referenced document is written before the ones that reference it (#42)
        OperationOrder.sort(unitOfWork, core.store.documents)
        // Marten writes a save's event operations before its document operations
        if (events) unitOfWork.sortWith(SessionEvents.EVENTS_FIRST)
        core.eventsPrepared = true
        try {
            for (i in listeners.indices) listeners[i].beforeSaveChanges(session)
        } catch (e: Throwable) {
            // the streams stay pending, and their statements are built again at the next save
            if (events) SessionEvents.unqueue(core, unitOfWork)
            core.lifetime.saveFailed(e)
            throw e
        } finally {
            core.eventsPrepared = false
        }
        return events
    }

    private fun save() {
        val session = root
        val listeners = core.listeners
        val unitOfWork = core.unitOfWork
        val events = prepareSave()
        // a patch nobody added an action to has no statement to write: it is left out, and the rest is saved (marten#6361)
        unitOfWork.removeIf { it is DocumentPatch<*> && it.isEmpty }
        if (!core.hasPendingWork) return core.nothingToSave()
        unitOfWork.build()
        core.requestCount += unitOfWork.pageCount
        try {
            core.lifetime.commit(unitOfWork)
        } catch (thrown: Throwable) {
            val e = core.describe(thrown, unitOfWork)
            unitOfWork.rewind()
            core.lifetime.saveFailed(e)
            if (events) {
                // Marten's tryApplyTombstoneEventsAsync (#43): the sequence numbers this save is known to have
                // drawn are filled by tombstones, written in the background and never waited for here; the ones
                // it may have drawn and never read are told to the observer
                core.store.tombstones.enqueueFor(session.tenantId, core.pendingStreams(), e, core.takeReplacedAttempts())
                // the streams stay pending, and their statements are built again at the next save
                SessionEvents.unqueue(core, unitOfWork)
            }
            throw e
        }
        // the save is stored, and the numbers of the attempts it took before that are not (#54)
        core.takeReplacedAttempts()?.saved()
        val streams = if (events) core.pendingStreams() else emptyList()
        val writes = core.aggregateWrites
        val written = if (writes != null && events) ArrayList(core.streams!!) else emptyList()
        core.streams?.clear()
        core.boundaries?.clear()
        core.forgetProjected()
        if (core.hasAfterCommitWork) {
            core.hasAfterCommitWork = false
            // the versions a write put reach the documents and the session only now that they are stored
            val versioned = ArrayList<AfterCommit>()
            for (operation in unitOfWork.operations) ((operation as? DocumentOperation)?.inner as? AfterCommit)?.let(versioned::add)
            core.lifetime.afterWrite { for (i in versioned.indices) versioned[i].committed() }
        }
        if (writes != null) {
            if (core.lifetime.transactionIsOpen) writes.discard() else writes.committed(written, unitOfWork.operations)
        }
        if (listeners.isEmpty()) {
            unitOfWork.reset()
            return
        }
        val committed = ChangeSetSnapshot(unitOfWork.operations, streams, core.store)
        unitOfWork.reset()
        val after = ArrayList(listeners)
        core.lifetime.afterCommit { for (i in after.indices) after[i].afterCommit(session, committed) }
    }

    // ---- tenants and closing ----

    final override fun forTenant(tenantId: String): DocumentSession {
        core.assertOpen()
        val storeOptions = core.store.options
        val corrected = if (core.options.allowAnyTenant) storeOptions.maybeCorrectTenantId(tenantId) else storeOptions.resolveTenantId(tenantId)
        val top = root
        if (corrected == top.tenantId) return top
        val nested = core.nested ?: HashMap<String, SessionImpl>().also { core.nested = it }
        // A conjoined document belongs to its tenant, so another tenant gets an identity map of its own (marten#4801)
        return nested.getOrPut(corrected) { nestedSession(corrected) }
    }

    protected open fun nestedSession(tenantId: String): SessionImpl = SessionImpl(core, tenantId, IdentityMap(), root)

    final override fun close() {
        if (parent != null || core.closed) return
        core.closed = true
        try {
            core.discardPendingWork()
        } finally {
            try {
                core.closeCursors()
            } finally {
                core.lifetime.close()
            }
        }
    }

    override fun toString(): String = "DocumentSession(${core.store.storeName}, tenant=$tenantId, tracking=${core.tracking})"
}

/** A session opened with `querySession`: the reads of a session and nothing else. */
internal class ReadOnlySession(core: SessionCore, tenantId: String, identityMap: IdentityMap, from: SessionImpl?) :
    SessionImpl(core, tenantId, identityMap, from) {
    override val isReadOnly: Boolean get() = true
    override fun nestedSession(tenantId: String): SessionImpl = ReadOnlySession(core, tenantId, IdentityMap(), root)
    override fun toString(): String = "QuerySession(${core.store.storeName}, tenant=$tenantId)"
}

/** JasperFx's store-agnostic listener as one of the store's own. */
internal class SaveListenerAdapter(private val inner: net.jasperfx.documents.DocumentCommitListener) : DocumentSessionListener {
    override fun beforeSaveChanges(session: DocumentSession) {
        if (inner is DocumentSaveListener) inner.beforeSaveChanges(session)
    }

    override fun afterCommit(session: DocumentSession, commit: ChangeSet) = inner.afterCommit(session, commit)
}

/** `loadMany` for one type: the ids the identity map answers, a handler for the others, and the merged answer. */
internal class LoadManyRequest<T : Any>(
    private val type: Class<T>,
    private val storage: DocumentStorage<T>,
    ids: Collection<*>,
    private val tracked: HashMap<Any, Any>?,
    private val core: SessionCore,
) {
    private val found = ArrayList<T>()
    private val missing = ArrayList<Any>()
    private var capture: Capture<List<T>>? = null

    init {
        // an id asked for twice gives its document once: the database sees to that for the ids it is asked for, and
        // this set for the ones the identity map answers
        val answered: HashSet<Any>? = if (tracked == null) null else HashSet()
        for (given in ids) {
            if (given == null) continue
            val id = storage.identityKey(given)
            val held = tracked?.get(id)
            // a document of another class of the hierarchy holds the id: it is not a T's, and the table has no other row for it
            if (held == null) missing.add(id) else if (answered!!.add(id) && type.isInstance(held)) found.add(type.cast(held))
        }
    }

    /** The handler that reads what the identity map does not hold, or null when it holds everything. */
    fun handler(session: StorageSession): QueryHandler<List<T>>? {
        if (missing.isEmpty()) return null
        return Capture(storage.loadManyHandler(missing, session)).also { capture = it }
    }

    /** After the read: map hits first, then what was loaded, each loaded document entered into the identity map. */
    fun result(): List<T> {
        val loaded = capture?.value ?: return found
        val listening = core.listeners.isNotEmpty()
        for (document in loaded) {
            if (tracked == null) {
                found.add(document)
                if (listening) core.documentLoaded(storage.identity(document), document)
            } else {
                val id = storage.identity(document)
                val existing = tracked.putIfAbsent(id, document)
                if (existing == null) found.add(document) else if (type.isInstance(existing)) found.add(type.cast(existing))
                if (listening && existing == null) core.documentLoaded(id, document)
            }
        }
        capture = null
        return found
    }
}

/** [QueryBatch] over a session: each item answers from the identity map where it can, the rest go in one composite. */
internal class QueryBatchImpl(private val session: SessionImpl) : QueryBatch, BatchEvents {
    private val items = ArrayList<Item>()
    private var executed = false

    private abstract class Item {
        /** Enlist what this item must read into [batch]. */
        abstract fun enlist(batch: BatchedQuery)
        /** After the round trip: complete the item's result. */
        abstract fun complete()
        /** The stream an exclusive fetch for writing locks, null for any other item. */
        open val lockedStream: Any? get() = null
    }

    override fun <T : Any> load(type: Class<T>, id: Any): BatchResult<T?> {
        assertPending()
        val storage = session.core.store.documents.storageFor(type)
        val key = storage.identityKey(id)
        val result = BatchResult<T?>()
        items.add(object : Item() {
            private var capture: Capture<T>? = null
            private var held: Any? = null

            override fun enlist(batch: BatchedQuery) {
                held = session.trackedDocumentsFor(type)?.get(key)
                if (held == null) batch.enlist(Capture(storage.loadHandler(key, session)).also { capture = it })
            }

            // the map's document for the id, unless it is of another class of the hierarchy: then the id is not a T's
            private fun mine(document: Any): T? = if (type.isInstance(document)) type.cast(document) else null

            override fun complete() {
                val tracked = held
                if (tracked != null) {
                    result.complete(mine(tracked))
                    return
                }
                val document = capture?.value
                if (document != null) {
                    val existing = session.trackedDocumentsFor(type)?.putIfAbsent(key, document)
                    if (existing == null && session.core.listeners.isNotEmpty()) session.core.documentLoaded(key, document)
                    result.complete(if (existing == null) document else mine(existing))
                } else {
                    result.complete(null)
                }
            }
        })
        return result
    }

    override fun <T : Any> loadMany(type: Class<T>, ids: Collection<*>): BatchResult<List<T>> {
        assertPending()
        val storage = session.core.store.documents.storageFor(type)
        val result = BatchResult<List<T>>()
        val requested = ArrayList(ids)
        items.add(object : Item() {
            private var request: LoadManyRequest<T>? = null

            override fun enlist(batch: BatchedQuery) {
                val r = LoadManyRequest(type, storage, requested, session.trackedDocumentsFor(type), session.core)
                request = r
                r.handler(session)?.let(batch::enlist)
            }

            override fun complete() = result.complete(request!!.result())
        })
        return result
    }

    private fun <T : Any> sqlItem(type: Class<T>, sql: BoundSql): BatchResult<List<T?>> {
        assertPending()
        val capture = Capture(session.sqlHandler(type, sql))
        val result = BatchResult<List<T?>>()
        items.add(object : Item() {
            override fun enlist(batch: BatchedQuery) = batch.enlist(capture)
            override fun complete() = result.complete(capture.value ?: emptyList())
        })
        return result
    }

    override fun <T : Any> query(type: Class<T>, sql: String, vararg parameters: Any?): BatchResult<List<T?>> = sqlItem(type, BoundSql.of(sql, parameters))

    override fun <T : Any> query(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): BatchResult<List<T?>> =
        sqlItem(type, BoundSql.of(placeholder, sql, parameters))

    override fun <T : Any> query(type: Class<T>, sql: String, parameters: Map<String, *>): BatchResult<List<T?>> = sqlItem(type, BoundSql.of(sql, parameters))

    /**
     * Any other read in the same round trip: the seam the event store's batched reads (stream state, fetch for
     * writing) join through. The handler writes one or more statements and reads their results in order.
     */
    fun <T> query(handler: QueryHandler<T>): BatchResult<T?> {
        assertPending()
        val result = BatchResult<T?>()
        items.add(object : Item() {
            private val capture = Capture(handler)
            override fun enlist(batch: BatchedQuery) = batch.enlist(capture)
            override fun complete() = result.complete(capture.value)
        })
        return result
    }

    // ---- events (#44): Marten's IBatchedQuery.Events ----

    override val events: BatchEvents get() = this

    override fun <T> queryByPlan(plan: BatchQueryPlan<T>): BatchResult<T> {
        assertPending()
        return plan.fetch(this)
    }

    private val eventStorage get() = session.core.store.events

    /** One event statement of the batch; a null answer of the handler is [whenNothing]. */
    private fun <R, T : R> eventItem(handler: QueryHandler<T>, whenNothing: R): BatchResult<R> {
        val result = BatchResult<R>()
        items.add(object : Item() {
            private val capture = Capture(handler)
            override fun enlist(batch: BatchedQuery) {
                // the first use of the event storage, as the session's own read is
                eventStorage.ensureStorage()
                batch.enlist(capture)
            }
            override fun complete() = result.complete(capture.value ?: whenNothing)
        })
        return result
    }

    private fun <T> answered(value: T): BatchResult<T> = BatchResult<T>().also { result ->
        items.add(object : Item() {
            override fun enlist(batch: BatchedQuery) = Unit
            override fun complete() = result.complete(value)
        })
    }

    override fun load(eventId: UUID): BatchResult<EventEnvelope<*>?> {
        assertPending()
        return eventItem<EventEnvelope<*>?, Event<*>>(eventStorage.singleEvent(eventId, session.tenantId), null)
    }

    override fun fetchStreamState(streamId: UUID): BatchResult<StreamState?> {
        assertPending()
        eventStorage.assertGuidIdentity()
        return eventItem<StreamState?, StreamState>(eventStorage.streamState(streamId, null, session.tenantId), null)
    }

    override fun fetchStreamState(streamKey: String): BatchResult<StreamState?> {
        assertPending()
        // as the session's call: a key names no stream of a store of Guid ids, and nothing is sent for it
        if (eventStorage.isGuid) return answered(null)
        return eventItem<StreamState?, StreamState>(eventStorage.streamState(null, streamKey, session.tenantId), null)
    }

    override fun fetchStream(streamId: UUID): BatchResult<List<EventEnvelope<*>>> = fetchStream(streamId, 0L, null, 0L)

    override fun fetchStream(streamId: UUID, version: Long): BatchResult<List<EventEnvelope<*>>> = fetchStream(streamId, version, null, 0L)

    override fun fetchStream(streamId: UUID, version: Long, timestamp: Instant?, fromVersion: Long): BatchResult<List<EventEnvelope<*>>> {
        assertPending()
        eventStorage.assertGuidIdentity()
        return eventItem<List<EventEnvelope<*>>, List<Event<*>>>(
            eventStorage.streamEvents(streamId, null, session.tenantId, version, timestamp, fromVersion), emptyList(),
        )
    }

    override fun fetchStream(streamKey: String): BatchResult<List<EventEnvelope<*>>> = fetchStream(streamKey, 0L, null, 0L)

    override fun fetchStream(streamKey: String, version: Long): BatchResult<List<EventEnvelope<*>>> = fetchStream(streamKey, version, null, 0L)

    override fun fetchStream(streamKey: String, version: Long, timestamp: Instant?, fromVersion: Long): BatchResult<List<EventEnvelope<*>>> {
        assertPending()
        eventStorage.assertStringIdentity()
        return eventItem<List<EventEnvelope<*>>, List<Event<*>>>(
            eventStorage.streamEvents(null, streamKey, session.tenantId, version, timestamp, fromVersion), emptyList(),
        )
    }

    // A stream named by a declared stream id type: the value it wraps, then as for that value
    override fun fetchStreamState(streamId: Any): BatchResult<StreamState?> =
        when (val id = eventStorage.readStreamIdOf(streamId)) {
            is UUID -> fetchStreamState(id)
            else -> fetchStreamState(id as String)
        }

    override fun fetchStream(streamId: Any): BatchResult<List<EventEnvelope<*>>> = fetchStream(streamId, 0L, null, 0L)

    override fun fetchStream(streamId: Any, version: Long): BatchResult<List<EventEnvelope<*>>> = fetchStream(streamId, version, null, 0L)

    override fun fetchStream(streamId: Any, version: Long, timestamp: Instant?, fromVersion: Long): BatchResult<List<EventEnvelope<*>>> =
        when (val id = eventStorage.readStreamIdOf(streamId)) {
            is UUID -> fetchStream(id, version, timestamp, fromVersion)
            else -> fetchStream(id as String, version, timestamp, fromVersion)
        }

    // ---- reads by tags (#51) ----

    override fun queryByTags(query: EventTagQuery): BatchResult<List<EventEnvelope<*>>> = queryByTags(query, false)

    override fun queryByTags(query: EventTagQuery, includeTags: Boolean): BatchResult<List<EventEnvelope<*>>> {
        assertPending()
        return eventItem<List<EventEnvelope<*>>, List<Event<*>>>(eventStorage.eventsByTags(query, session.tenantId, includeTags), emptyList())
    }

    override fun <T : Any> aggregateByTags(aggregateType: Class<T>, query: EventTagQuery): BatchResult<T?> {
        assertPending()
        val capture = Capture(eventStorage.eventsByTags(query, session.tenantId, false))
        val result = BatchResult<T?>()
        items.add(object : Item() {
            override fun enlist(batch: BatchedQuery) {
                eventStorage.ensureStorage()
                batch.enlist(capture)
            }
            override fun complete() =
                result.complete(eventStorage.aggregateTagged(aggregateType, capture.value ?: emptyList(), session.projectionSession))
        })
        return result
    }

    override fun eventsExist(query: EventTagQuery): BatchResult<Boolean> {
        assertPending()
        return eventItem<Boolean, Boolean>(eventStorage.eventsExist(query, session.tenantId), false)
    }

    // ---- the fetches (#48), each answered where the session's own call is: see Fetches ----

    private val fetches: Fetches get() = (session.events as SessionEvents).fetches

    private fun <T : Any> writing(type: Class<T>, streamId: Any, expected: Long?, exclusive: Boolean): BatchResult<EventStream<T>> {
        assertPending()
        val fetch = fetches.writing(type, streamId, expected, exclusive)
        val result = BatchResult<EventStream<T>>()
        items.add(object : Item() {
            override fun enlist(batch: BatchedQuery) = fetch.enlist(batch)
            override fun complete() = result.complete(fetch.complete())
            override val lockedStream: Any? get() = if (exclusive) fetch.identity else null
        })
        return result
    }

    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, id: UUID): BatchResult<EventStream<T>> = writing(aggregateType, id, null, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamKey: String): BatchResult<EventStream<T>> =
        writing(aggregateType, streamKey, null, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamId: Any): BatchResult<EventStream<T>> = writing(aggregateType, streamId, null, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, id: UUID, expectedVersion: Long): BatchResult<EventStream<T>> =
        writing(aggregateType, id, expectedVersion, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamKey: String, expectedVersion: Long): BatchResult<EventStream<T>> =
        writing(aggregateType, streamKey, expectedVersion, false)
    override fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamId: Any, expectedVersion: Long): BatchResult<EventStream<T>> =
        writing(aggregateType, streamId, expectedVersion, false)
    override fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, id: UUID): BatchResult<EventStream<T>> = writing(aggregateType, id, null, true)
    override fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, streamKey: String): BatchResult<EventStream<T>> =
        writing(aggregateType, streamKey, null, true)
    override fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, streamId: Any): BatchResult<EventStream<T>> =
        writing(aggregateType, streamId, null, true)

    override fun <T : Any> fetchForWritingByTags(aggregateType: Class<T>, query: EventTagQuery): BatchResult<EventBoundary<T>> {
        assertPending()
        val fetch = BoundaryFetch(session, session.events as SessionEvents, aggregateType, query)
        val result = BatchResult<EventBoundary<T>>()
        items.add(object : Item() {
            override fun enlist(batch: BatchedQuery) = fetch.enlist(batch)
            override fun complete() = result.complete(fetch.complete())
        })
        return result
    }

    override fun <T : Any> fetchLatest(aggregateType: Class<T>, id: UUID): BatchResult<T?> = fetchLatest(aggregateType, id as Any)
    override fun <T : Any> fetchLatest(aggregateType: Class<T>, streamKey: String): BatchResult<T?> = fetchLatest(aggregateType, streamKey as Any)
    override fun <T : Any> fetchLatest(aggregateType: Class<T>, streamId: Any): BatchResult<T?> {
        assertPending()
        val fetch = fetches.latest(aggregateType, streamId)
        val result = BatchResult<T?>()
        items.add(object : Item() {
            override fun enlist(batch: BatchedQuery) = fetch.enlist(batch)
            override fun complete() = result.complete(fetch.complete())
        })
        return result
    }

    /**
     * Marten's `asStreamLocked`: a batch that timed out waiting for a stream one of its exclusive fetches locks.
     * The driver does not say which statement was cancelled. When every item is an exclusive fetch it was one of
     * theirs; beside other items the server's own words decide ([StreamLocks.waitedForARow]), so a slow query in
     * the same batch keeps its own error.
     */
    private fun asStreamLocked(e: Throwable): StreamLockedException? {
        val streams = items.mapNotNull { it.lockedStream }
        if (streams.isEmpty() || !StreamLocks.maybeLocked(e)) return null
        if (streams.size < items.size && !StreamLocks.waitedForARow(e)) return null
        return StreamLockedException(if (streams.size == 1) streams[0] else streams, e)
    }

    override fun execute() {
        assertPending()
        session.core.assertOpen()
        executed = true
        val core = session.core
        val batch = core.batch
        try {
            for (i in items.indices) items[i].enlist(batch)
            if (batch.size > 0) {
                core.requestCount++
                core.lifetime.executeRead(batch)
            }
        } catch (e: Throwable) {
            throw asStreamLocked(e) ?: e
        } finally {
            batch.reset()
        }
        for (i in items.indices) items[i].complete()
    }

    private fun assertPending() = check(!executed) { "This batch has already been executed. Create a new one." }
}

/** A session as a projection's handler sees it: a load by id, through the session and so through its identity map. */
private class SessionProjectionSession(private val session: SessionImpl) : ProjectionSession {
    @Suppress("UNCHECKED_CAST")
    override fun <T> load(type: Class<T>, id: Any): T? = session.load(type as Class<Any>, id) as T?
}
