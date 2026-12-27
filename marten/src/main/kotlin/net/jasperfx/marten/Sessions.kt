package net.jasperfx.marten

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamAction
import net.jasperfx.marten.events.EventStoreOperations
import net.jasperfx.marten.events.QueryEventStore
import net.jasperfx.documents.PatchExpression
import net.jasperfx.documents.DocumentChangeSet
import net.jasperfx.documents.DocumentSessionOperations
import net.jasperfx.weasel.StorageOperation
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/** What a session remembers of the documents it loads and stores: Marten's `DocumentTracking`, without dirty tracking. */
enum class DocumentTracking {
    /** Nothing: a lightweight session. The default. */
    NONE,

    /** An identity map: one instance per document id for the life of the session. */
    IDENTITY_ONLY,
}

/** The transaction isolation of a session. PostgreSQL has no read uncommitted, so there is no constant for it. */
enum class IsolationLevel(
    /** The `java.sql.Connection.TRANSACTION_*` constant. */
    val jdbcLevel: Int,
) {
    /** The default. The session holds nothing between calls: every read and every save takes a connection and returns it. */
    READ_COMMITTED(Connection.TRANSACTION_READ_COMMITTED),

    /** One snapshot for the session: it takes a connection at its first read and holds that transaction until `saveChanges()` or `close()`. */
    REPEATABLE_READ(Connection.TRANSACTION_REPEATABLE_READ),

    /** As [REPEATABLE_READ], at serializable. */
    SERIALIZABLE(Connection.TRANSACTION_SERIALIZABLE),
}

/** Whether a session makes its optimistic concurrency checks: Marten's `ConcurrencyChecks`. */
enum class ConcurrencyChecks {
    /** The default. */
    ENABLED,

    /**
     * The session's writes skip their version checks: `store` overwrites whatever version or revision is stored
     * (Marten's overwrite statement, which writes the next numeric revision), and `update` no longer looks at the
     * Guid version. The calls that name a version or a revision keep their check.
     */
    DISABLED,
}

/**
 * How a session is opened: Marten's `SessionOptions`. Immutable; built with [builder] from Java and Kotlin alike.
 * A new setting is a new [Builder] member and a new property here, never a new parameter.
 */
class SessionOptions private constructor(b: Builder) {
    /** [DocumentTracking.NONE] by default. `lightweightSession(options)` and `identitySession(options)` replace it. */
    val tracking: DocumentTracking = b.tracking

    /**
     * The limit on each round trip of the session, or null for the store's [StoreOptions.commandTimeout]. Zero means
     * no limit.
     */
    val timeout: Duration? = b.timeout

    /** [IsolationLevel.READ_COMMITTED] by default. */
    val isolationLevel: IsolationLevel = b.isolationLevel

    /** The session's tenant, or null for the default tenant. */
    val tenantId: String? = b.tenantId

    /** Let the session use the default tenant even when the store has [StoreOptions.defaultTenantUsageEnabled] off. */
    val allowAnyTenant: Boolean = b.allowAnyTenant

    /** [ConcurrencyChecks.ENABLED] by default. */
    val concurrencyChecks: ConcurrencyChecks = b.concurrencyChecks

    /** This session's listeners, called after the store's own. */
    val listeners: List<DocumentSessionListener> = java.util.List.copyOf(b.listeners)

    /** A builder holding these settings. */
    fun toBuilder(): Builder {
        val builder = Builder().tracking(tracking).isolationLevel(isolationLevel).allowAnyTenant(allowAnyTenant)
            .concurrencyChecks(concurrencyChecks)
        builder.timeout = timeout
        builder.tenantId = tenantId
        builder.listeners.addAll(listeners)
        return builder
    }

    override fun toString(): String =
        "SessionOptions(tracking=$tracking, timeout=$timeout, isolationLevel=$isolationLevel, tenantId=$tenantId, " +
            "allowAnyTenant=$allowAnyTenant, concurrencyChecks=$concurrencyChecks, listeners=${listeners.size})"

    /** Every setting starts at its default; [build] may be called more than once. */
    class Builder internal constructor() {
        internal var tracking: DocumentTracking = DocumentTracking.NONE
        internal var timeout: Duration? = null
        internal var isolationLevel: IsolationLevel = IsolationLevel.READ_COMMITTED
        internal var tenantId: String? = null
        internal var allowAnyTenant: Boolean = false
        internal var concurrencyChecks: ConcurrencyChecks = ConcurrencyChecks.ENABLED
        internal val listeners: MutableList<DocumentSessionListener> = ArrayList()

        fun tracking(value: DocumentTracking): Builder { tracking = value; return this }

        /** The limit on each round trip. Zero means no limit; a negative value is refused. */
        fun timeout(value: Duration): Builder {
            require(!value.isNegative) { "timeout must not be negative" }
            timeout = value
            return this
        }

        fun isolationLevel(value: IsolationLevel): Builder { isolationLevel = value; return this }
        fun tenantId(value: String): Builder { tenantId = value; return this }
        fun allowAnyTenant(value: Boolean): Builder { allowAnyTenant = value; return this }
        fun concurrencyChecks(value: ConcurrencyChecks): Builder { concurrencyChecks = value; return this }

        /** Add a listener for this session only. */
        fun listener(value: DocumentSessionListener): Builder { listeners += value; return this }

        fun build(): SessionOptions = SessionOptions(this)
    }

    companion object {
        /** Every setting at its default: a lightweight session of the default tenant at read committed. */
        @JvmField val DEFAULTS: SessionOptions = Builder().build()

        @JvmStatic fun builder(): Builder = Builder()

        /** The defaults for [tenantId]: Marten's `SessionOptions.ForTenant`. */
        @JvmStatic fun forTenant(tenantId: String): SessionOptions = Builder().tenantId(tenantId).build()
    }
}

/**
 * A read-only session: Marten's `IQuerySession`. Opened from the store (`DocumentStore.querySession`), cheap to open,
 * and closed by its caller. **Not thread-safe**: one session belongs to one unit of work on one thread at a time.
 *
 * A session exposes no connection and joins none. At [IsolationLevel.READ_COMMITTED] it holds nothing between calls.
 */
interface QuerySession : AutoCloseable {
    /** The store that opened this session. */
    val store: DocumentStore

    /** The store's serializer. */
    val serializer: StoreSerializer

    /** The session's tenant, as the store keeps it. */
    val tenantId: String

    /** How many round trips this session has made to the database, commits not counted: Marten's `RequestCount`. */
    val requestCount: Int

    /**
     * Copied onto the events this session appends, when the store keeps correlation ids. Starts as what the store's
     * [CorrelationSource] returned; a value set here replaces it.
     */
    var correlationId: String?

    /** As [correlationId], for the causation id. */
    var causationId: String?

    /** The document of [type] with [id], or null. One round trip, or none when the identity map already holds it. */
    fun <T : Any> load(type: Class<T>, id: Any): T?

    /**
     * The documents of [type] with [ids]; an id with no document is left out. One round trip for the ids the identity
     * map does not hold. Documents already in the identity map come first, then the others as the database returned them.
     */
    fun <T : Any> loadMany(type: Class<T>, ids: Collection<*>): List<T>

    /** True when a document of [type] with [id] is stored: Marten's `CheckExistsAsync`. One round trip, reading no document. */
    fun <T : Any> checkExists(type: Class<T>, id: Any): Boolean

    /**
     * The Guid version this session knows for [document], or null: Marten's `VersionFor`. A session knows the version
     * of a document it loaded, or wrote and saved, when the type is stored with optimistic concurrency; it is the
     * version the session's next write of that document expects. Nothing is read from the database.
     */
    fun versionFor(document: Any): UUID?

    /**
     * What the store holds about [document] beside the document itself, read from its row: Marten's
     * `MetadataForAsync`. Null when the document is not stored (for this session's tenant, on a multi-tenanted type).
     * One round trip, whatever the session has loaded.
     */
    fun metadataFor(document: Any): DocumentMetadata?

    /**
     * A query written as SQL: Marten's `QueryAsync<T>(sql, parameters)` (#41, `docs/marten/RAW_SQL.md`). One round
     * trip. The name is provisional until the typed query has its entry point (#28).
     *
     * **A where-fragment** (anything that is not a whole select) returns documents of [type]. The store puts
     * `select … from <the type's table> as d` in front of it, with a space when it starts with `where` or `order` or
     * holds ` where `, and with ` where ` otherwise: `"where d.data ->> 'lastName' = ?"`, `"order by d.id"`,
     * `"d.id = ?"`. The rows are read as a load reads them: through the identity map, with the version tracked and
     * the metadata members set.
     *
     * **As in Marten, nothing else is added: no tenant filter, no soft-delete filter and no sub-class filter.** On a
     * multi-tenanted type a fragment returns every tenant's documents unless it says `d.tenant_id = ?` itself; on a
     * soft-deleted type it returns the deleted ones unless it says `d.mt_deleted = false`.
     *
     * **A whole select** (the SQL starts with `select`, or with `with` and has a `select` outside parentheses) is
     * sent as written, and its first column is read: as the value for a scalar [type] (`String`, `Integer`,
     * `Long`, `UUID`, `Instant` and the others [AdvancedSql] lists), else as JSON deserialized into [type]. A
     * document read this way does not pass through the identity map and no version is tracked.
     *
     * [parameters] are bound in order where the SQL has `?`. A `?` inside a string literal or a comment is not a
     * parameter, `??` is a literal question mark, and a number of values that differs from the number of
     * placeholders is refused before anything is sent. A SQL null is a null element; a fragment returns none.
     */
    fun <T : Any> query(type: Class<T>, sql: String, vararg parameters: Any?): List<T?>

    /** [query] with [placeholder] where a value goes, for SQL that uses `?` itself (the `jsonb` operators). */
    fun <T : Any> query(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): List<T?>

    /**
     * [query] with named parameters: `:name` in the SQL takes the value of that key of [parameters]. Names are
     * matched exactly; a name may be used more than once, `::` is a cast, and a `:name` that is no key stays as
     * written. A null value has no type of its own: where the server cannot tell one from the SQL, cast it
     * (`:name::text is null`).
     */
    fun <T : Any> query(type: Class<T>, sql: String, parameters: Map<String, *>): List<T?>

    /** Marten's advanced SQL calls: scalars, documents and rows of up to three values from a whole statement. */
    val advancedSql: AdvancedSql

    /** The event store as this session reads it (#8, `docs/marten/EVENTS.md`): Marten's `session.Events`. */
    val events: QueryEventStore

    /**
     * The next value of the sequence [sequenceName], as an `int`: Marten's `NextSequenceValue`. The name is bound as
     * a value and resolved by the server as it resolves any name written in SQL (`my_schema.my_sequence`; a name that
     * needs quotes carries them), so it is never part of the statement's text. One round trip. A value past the
     * range of an `int` fails; ask for [nextSequenceValueAsLong].
     */
    fun nextSequenceValue(sequenceName: String): Int

    /** [nextSequenceValue] for a sequence named by its schema and name, each quoted as an identifier. */
    fun nextSequenceValue(sequenceName: net.jasperfx.weasel.DbObjectName): Int

    /** The next value of the sequence [sequenceName]: Marten's `NextSequenceValueAsLong`. See [nextSequenceValue]. */
    fun nextSequenceValueAsLong(sequenceName: String): Long

    /** [nextSequenceValueAsLong] for a sequence named by its schema and name, each quoted as an identifier. */
    fun nextSequenceValueAsLong(sequenceName: net.jasperfx.weasel.DbObjectName): Long

    /** A batch of reads sent as one composite in one round trip: Marten's `CreateBatchQuery`. */
    fun createBatchQuery(): QueryBatch

    /**
     * Run [plan] against this session: Marten's `QueryByPlanAsync`. A plan is the reusable form of a query
     * ([QueryPlan]); what it reads, and in how many round trips, is the plan's own.
     */
    fun <T> queryByPlan(plan: QueryPlan<T>): T

    /**
     * This session for another tenant: Marten's `ForTenant`. It shares this session's unit of work, transaction and
     * listeners, so one `saveChanges()` writes both. It has its own identity map unless [tenantId] is this session's
     * own tenant. Closing it does nothing; close the session it came from.
     */
    fun forTenant(tenantId: String): QuerySession

    /** Roll back and release whatever the session holds. Pending work that was never saved is discarded. */
    override fun close()
}

/**
 * What a session reads and writes, without saving it: Marten's `IDocumentOperations`. [DocumentSession] adds the save;
 * a projection is handed one that has none ([net.jasperfx.marten.events.ProjectionOperations]), because the save that
 * runs the projection writes what the projection queued (#50). A helper that only queues work takes this type.
 */
interface DocumentOperations : QuerySession {
    /**
     * The event store as this session writes it (#8, `docs/marten/EVENTS.md`): Marten's `session.Events`. A stream
     * started or appended to here is written by [saveChanges], in the same round trip as the documents.
     */
    override val events: EventStoreOperations

    /**
     * Queue an insert-or-replace of each document: Marten's `Store`. The documents may be of any mix of types; each
     * is stored as its runtime class, so there is no separate untyped form (Marten's `StoreObjects`). Nothing is
     * written until [saveChanges].
     *
     * A document whose id is not set is given one here, when its id member is settable (a Kotlin `var`, a Java
     * setter): a new `UUID`, or the next `int` or `long` of the type's HiLo sequence (a plain numeric id counts as
     * not set at zero or below, as in Marten). An id the store cannot assign fails this call with a
     * [DocumentIdRequiredException]; for a read-only numeric id, draw it first with [nextId]. See
     * `docs/marten/DOCUMENTS.md`.
     */
    fun store(vararg documents: Any)

    /** [store] for a collection of documents. */
    fun store(documents: Collection<*>)

    /**
     * Queue an insert of each document: Marten's `Insert`. Ids are assigned as [store] assigns them. The save fails
     * with a `DocumentAlreadyExistsException` when an id is already stored, and then writes nothing.
     */
    fun insert(vararg documents: Any)

    /** [insert] for a collection of documents. */
    fun insert(documents: Collection<*>)

    /**
     * Queue a replacement of each document: Marten's `Update`. The save fails with a [NonExistentDocumentException]
     * when an id is not stored, and then writes nothing. A document with an empty id is refused here. For a type
     * stored with optimistic concurrency the replacement is guarded by the Guid version in every session, one with
     * its concurrency checks off included, as Marten's `Update` is: only [store] overwrites.
     */
    fun update(vararg documents: Any)

    /** [update] for a collection of documents. */
    fun update(documents: Collection<*>)

    /**
     * The next id of [documentType]'s HiLo sequence, for a document that is constructed with its id: a type whose
     * `int` or `long` id member is read-only (a Kotlin `val`, a record component), which the store cannot assign.
     * `new Invoice(session.nextId(Invoice.class), …)`; a strong-typed id wraps it, `new InvoiceId(session.nextId(…))`.
     *
     * It is the sequence [store] and [insert] assign a settable id from, so the two never give the same id. The id
     * is drawn at this call. It costs no round trip while the store holds a block or has prefetched the next one;
     * otherwise the calling thread reserves a block in one round trip on a connection of its own. Either way it is
     * outside this session's unit of work. An id that is drawn and never stored is
     * a gap; nothing gives it back.
     *
     * Refused for a type whose id is not an `int`, a `long` or a type wrapping one. For an `int` id the answer fits
     * an `int`; [nextIntId] answers it as one.
     */
    fun nextId(documentType: Class<*>): Long

    /** [nextId] for a type whose id is an `int`, or wraps one. Refused for a `long` id, which may not fit. */
    fun nextIntId(documentType: Class<*>): Int

    /**
     * Queue an insert-or-replace of [document] that goes through only while the stored Guid version is [version]:
     * Marten's `UpdateExpectedVersion`. For a type stored with optimistic concurrency; any other type is refused
     * here. The save fails with a `ConcurrencyException` when another version is stored, and then writes nothing. A
     * document that is not stored yet is inserted.
     */
    fun updateExpectedVersion(document: Any, version: UUID)

    /**
     * Queue an insert-or-replace of [document] at the numeric [revision]: Marten's `UpdateRevision`. For a type
     * stored with numeric revisions; any other type is refused here. The revision is written as given, and only
     * over a lower stored one (or as a new document's first); 0 writes the next revision. The save fails with a
     * `ConcurrencyException` when the stored revision is [revision] or higher, and then writes nothing.
     *
     * [store] does the same with the revision the document's own [Version] member holds.
     */
    fun updateRevision(document: Any, revision: Long)

    /**
     * [updateRevision] that leaves the stored document alone when its revision is [revision] or higher, without
     * failing the save: Marten's `TryUpdateRevision`.
     */
    fun tryUpdateRevision(document: Any, revision: Long)

    /**
     * Queue the deletion of [document], by its id: Marten's `Delete(T)`. Deleting a document that is not stored does
     * nothing. To delete by id alone, name the type: [delete] with a class, or `delete<T>(id)` in Kotlin.
     *
     * On a soft-deleted type the row stays, marked deleted with the time, and the members mapped to
     * `mt_deleted` and `mt_deleted_at` are set on [document] at this call. A document that is already deleted keeps
     * the time of its first delete.
     */
    fun delete(document: Any)

    /** Queue the deletion of the document of [type] with [id]: Marten's `Delete<T>(id)`. The document is not read. */
    fun <T : Any> delete(type: Class<T>, id: Any)

    /**
     * Queue the removal of [document]'s row, on a soft-deleted type too: Marten's `HardDelete(T)`. On any other type
     * it is [delete].
     */
    fun hardDelete(document: Any)

    /** Queue the removal of the row of the [type] with [id], on a soft-deleted type too: Marten's `HardDelete<T>(id)`. */
    fun <T : Any> hardDelete(type: Class<T>, id: Any)

    /** Copied onto the events this session appends, when the store keeps user names: Marten's `LastModifiedBy`. */
    var lastModifiedBy: String?

    /**
     * A patch of the document of [type] with [id]: a change made to the stored document in place, without loading
     * it (#39, Marten's `Patch<T>(id)`). Add actions to what comes back; they are applied in the order they were
     * added, in one statement of this session's unit of work, at the place of this call among the session's other
     * work. A patch with no action does nothing at the save.
     *
     * [id] is any id the type's mapping takes, as `load` takes it. The patch reaches the document of this session's
     * tenant and never a soft-deleted one, and an id that is not stored is not an error. It checks no version, and
     * it moves the version, the last-modified time and the session's tracking columns as a write does.
     *
     * A document this session holds is not touched: it keeps the state it had, so storing it afterwards writes that
     * state over the patch (or, for an optimistically concurrent type, is refused).
     */
    fun <T : Any> patch(type: Class<T>, id: Any): PatchExpression<T>

    /** Set a header copied onto the events this session appends, when the store keeps headers. */
    fun setHeader(key: String, value: Any?)

    /** The header [key], or null. */
    fun getHeader(key: String): Any?

    /** The session's headers. Read-only. */
    val headers: Map<String, Any?>

    /** Whether this session's writes make their optimistic concurrency checks. */
    val concurrencyChecks: ConcurrencyChecks

    /**
     * Queue any operation into this session's unit of work: Marten's `QueueOperation`. It is written by the same
     * composite, in the same transaction, as everything else the session saves. This is how an outbox joins the unit
     * of work.
     */
    fun queueOperation(operation: StorageOperation)

    /**
     * Queue one SQL statement with `?` placeholders: Marten's `QueueSqlCommand`. Every value is bound as a parameter.
     * A trailing semicolon is dropped; a statement that holds another semicolon is refused, since one call queues one
     * statement.
     */
    fun queueSqlCommand(sql: String, vararg parameters: Any?)

    /**
     * [queueSqlCommand] with [placeholder] marking the parameters instead of `?`, for SQL that uses `?` itself
     * (the `jsonb` operators).
     */
    fun queueSqlCommand(placeholder: Char, sql: String, vararg parameters: Any?)

    /** Keep an identity map for [type] in this session, whatever its tracking: Marten's `UseIdentityMapFor<T>`. */
    fun useIdentityMapFor(type: Class<*>)

    override fun forTenant(tenantId: String): DocumentOperations
}

/**
 * A session that writes: Marten's `IDocumentSession`. Work is queued on the session and written by [saveChanges] as
 * one unit of work: one composite statement in one round trip, in one transaction.
 *
 * There is no automatic dirty checking: a document is written because it was stored, never because it changed.
 */
interface DocumentSession : DocumentOperations, DocumentSessionOperations {
    /**
     * The session's listeners, in calling order: the store's, then the session's own. A listener may be added while
     * the session is open.
     */
    val listeners: MutableList<DocumentSessionListener>

    /** What [saveChanges] would write now: Marten's `PendingChanges`. */
    val pendingChanges: PendingChanges

    /** Forget [document]: out of the identity map, and its pending writes out of the unit of work. */
    fun eject(document: Any)

    /** [eject] every document of [type]. */
    fun ejectAllOfType(type: Class<*>)

    /** Discard everything queued and not yet saved. The identity map is kept. */
    fun ejectAllPendingChanges()

    /**
     * Write everything queued, as one unit of work, and commit. With nothing queued it does nothing: no round trip,
     * no listener call. When it fails nothing was committed and the queued work is kept.
     */
    override fun saveChanges()

    override fun forTenant(tenantId: String): DocumentSession
}

/** What a unit of work wrote, as a [DocumentSessionListener] sees it after the commit: Marten's `IChangeSet`. */
interface ChangeSet : DocumentChangeSet {
    /** The streams started or appended to, with their events: Marten's `GetStreams()`. */
    fun streams(): List<StreamAction>

    /**
     * The events of every stream, each with its metadata: Marten's `GetEvents()`. These are the instances the save
     * writes, so one that is kept has the version and the sequence the server gave it once the save has run; before
     * that a version nobody knows yet is 0, as in JasperFx (see `docs/marten/EVENTS.md`).
     *
     * An event a decider handed to the command pipeline as JSON is read here into the class registered under its type
     * name. A name no class has fails with [net.jasperfx.events.UnknownEventTypeException]. What is stored stays the
     * decider's own JSON.
     */
    fun events(): List<EventEnvelope<*>>

    /** Every operation of the unit of work, in the order it was written. */
    fun operations(): List<StorageOperation>
}

/** What a session has queued and not yet saved: Marten's `IUnitOfWork`. A snapshot per call. */
interface PendingChanges : ChangeSet {
    /** True when [DocumentSession.saveChanges] has something to write. */
    fun hasOutstandingWork(): Boolean

    /** The pending operations that write a document of [documentType]. */
    fun operationsFor(documentType: Class<*>): List<StorageOperation>
}

/**
 * Reads collected into one composite and sent in one round trip: Marten's `IBatchedQuery`. Each call returns a
 * [BatchResult] that can be read only after [execute]. A batch is executed once.
 */
interface QueryBatch {
    /** The document of [type] with [id], or null, once the batch has run. */
    fun <T : Any> load(type: Class<T>, id: Any): BatchResult<T?>

    /** The documents of [type] with [ids], once the batch has run. See [QuerySession.loadMany]. */
    fun <T : Any> loadMany(type: Class<T>, ids: Collection<*>): BatchResult<List<T>>

    /** A query written as SQL, once the batch has run: Marten's `IBatchedQuery.Query<T>(sql, …)`. See [QuerySession.query]. */
    fun <T : Any> query(type: Class<T>, sql: String, vararg parameters: Any?): BatchResult<List<T?>>

    /** [query] with [placeholder] where a value goes. */
    fun <T : Any> query(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): BatchResult<List<T?>>

    /** [query] with named parameters. */
    fun <T : Any> query(type: Class<T>, sql: String, parameters: Map<String, *>): BatchResult<List<T?>>

    /** The event reads of this batch (#44): Marten's `IBatchedQuery.Events`. */
    val events: net.jasperfx.marten.events.BatchEvents

    /** What [plan] reads, once the batch has run: Marten's `IBatchedQuery.QueryByPlan`. */
    fun <T> queryByPlan(plan: BatchQueryPlan<T>): BatchResult<T>

    /** Send every read in one round trip; none at all when the identity map answered them all. */
    fun execute()
}

/** One answer of a [QueryBatch]. Reading it before the batch was executed fails at once, where the mistake is. */
class BatchResult<T> internal constructor() {
    private var ready = false
    private var value: T? = null

    /** True once the batch has run. */
    val isReady: Boolean get() = ready

    /** The answer. Throws [IllegalStateException] before [QueryBatch.execute]. */
    @Suppress("UNCHECKED_CAST")
    fun get(): T {
        check(ready) { "This result belongs to a batch that has not been executed yet. Call execute() on the batch first." }
        return value as T
    }

    internal fun complete(result: T) { value = result; ready = true }
}

/** [QuerySession.load] with the type from the call site. */
inline fun <reified T : Any> QuerySession.load(id: Any): T? = load(T::class.java, id)

/** [QuerySession.loadMany] with the type from the call site. */
inline fun <reified T : Any> QuerySession.loadMany(ids: Collection<*>): List<T> = loadMany(T::class.java, ids)
inline fun <reified T : Any> QuerySession.checkExists(id: Any): Boolean = checkExists(T::class.java, id)

/**
 * [QuerySession.query] by SQL with the type from the call site, for a result that holds no SQL null (a fragment's
 * never does): `session.query<User>("where d.data ->> 'lastName' = ?", "Miller")`.
 */
inline fun <reified T : Any> QuerySession.query(sql: String, vararg parameters: Any?): List<T> =
    query(T::class.java, sql, *parameters).requireNoNulls()

/** [QuerySession.query] by SQL with named parameters and the type from the call site. */
inline fun <reified T : Any> QuerySession.query(sql: String, parameters: Map<String, *>): List<T> =
    query(T::class.java, sql, parameters).requireNoNulls()

/** Queue the deletion of the `T` with [id]. The type argument is required: `session.delete<Invoice>(id)`. */
inline fun <reified T : Any> DocumentSession.delete(id: Any) = delete(T::class.java, id)

/** `session.patch<Order>(id)`, for Kotlin. Java uses [DocumentSession.patch] with a `Class`. */
inline fun <reified T : Any> DocumentSession.patch(id: Any): PatchExpression<T> = patch(T::class.java, id)

/** Queue the removal of the row of the `T` with [id], on a soft-deleted type too: `session.hardDelete<Invoice>(id)`. */
inline fun <reified T : Any> DocumentSession.hardDelete(id: Any) = hardDelete(T::class.java, id)

/** [QueryBatch.load] with the type from the call site. */
inline fun <reified T : Any> QueryBatch.load(id: Any): BatchResult<T?> = load(T::class.java, id)

/** [QueryBatch.loadMany] with the type from the call site. */
inline fun <reified T : Any> QueryBatch.loadMany(ids: Collection<*>): BatchResult<List<T>> = loadMany(T::class.java, ids)

/** [DocumentSession.useIdentityMapFor] with the type from the call site. */
inline fun <reified T : Any> DocumentSession.useIdentityMapFor() = useIdentityMapFor(T::class.java)

/** [DocumentSession.nextId] for the document type [T]: `Invoice(id = session.nextId<Invoice>(), …)`. */
inline fun <reified T : Any> DocumentSession.nextId(): Long = nextId(T::class.java)

/** [DocumentSession.nextIntId] for the document type [T]. */
inline fun <reified T : Any> DocumentSession.nextIntId(): Int = nextIntId(T::class.java)

/** [DocumentSession.ejectAllOfType] with the type from the call site. */
inline fun <reified T : Any> DocumentSession.ejectAllOfType() = ejectAllOfType(T::class.java)
