package net.jasperfx.critterstack.spring

import net.jasperfx.documents.DocumentSaveListener
import net.jasperfx.documents.PatchExpression
import net.jasperfx.marten.AdvancedSql
import net.jasperfx.marten.ConcurrencyChecks
import net.jasperfx.marten.DocumentMetadata
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.PendingChanges
import net.jasperfx.marten.QueryBatch
import net.jasperfx.marten.QueryPlan
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.events.EventStoreOperations
import net.jasperfx.marten.sessions.JoinedSession
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.StorageOperation
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * Mode C's [DocumentSession]: one object to inject anywhere, which hands every call to the session of the current
 * Spring transaction. It is to the store what Spring's shared `EntityManager` is to JPA.
 *
 * ```java
 * @Transactional
 * public void place(Order order) {
 *     session.store(order);                                       // queued
 *     jdbc.update("insert into audit values (?)", order.id());    // the same transaction, the same connection
 * }                                                               // one round trip for the session, then the commit
 * ```
 *
 * - **One session per transaction**, opened at the first call and closed with the transaction. A `REQUIRES_NEW`
 *   method has a session of its own, and the outer one is back when it returns. A `NESTED` method shares the outer
 *   session: what it queued is dropped when it is rolled back.
 * - **One flush.** What is queued is written in one round trip in `beforeCommit`, just before the commit. A
 *   transaction that queued nothing sends nothing, and a rolled back one drops its work without sending it.
 * - **A failed flush fails the commit**: the transaction is rolled back and the caller of the `@Transactional` method
 *   gets the session's exception, a `ConcurrencyException` for instance.
 * - **No flush before a query**, unlike JPA: a read sees what the transaction has written, and not what is queued.
 *   Call [saveChanges] where a later read or statement of the same transaction needs it. It commits nothing.
 * - **Outside a transaction every call throws** `IllegalTransactionStateException`, reads included, except [store],
 *   [serializer], [close] and `toString`. There is no session to fall back to: open one from the [store].
 *
 * The transaction must be on the store's `DataSource`; one of another `DataSource` is refused. Isolation, read-only and
 * propagation are Spring's (`@Transactional`), so the [options] may not name an isolation level. A flush in a read-only
 * transaction is refused by the server.
 *
 * **Other callbacks of the transaction.** The flush runs at Spring's lowest precedence. A `BEFORE_COMMIT` listener that
 * runs after it finds a session that no longer takes writes, and gets an exception that says so: give the listener an
 * `@Order`. After the commit, use a new transaction (`REQUIRES_NEW`).
 *
 * Thread-safe, as Spring's transactions are: each thread has its own transaction and so its own session. Do not keep
 * what comes from a session ([events], [forTenant], [createBatchQuery]) beyond the transaction.
 */
class TransactionBoundSession @JvmOverloads constructor(
    /** The store the sessions belong to. */
    override val store: DocumentStore,
    private val options: SessionOptions = SessionOptions.DEFAULTS,
) : DocumentSession {
    init {
        JoinedSession.requireDefaultIsolation(options)
    }

    /** The current transaction's session, opened now when this is the transaction's first call. */
    private val current: DocumentSession
        get() {
            (TransactionSynchronizationManager.getResource(this) as? SessionOfTransaction)?.let { return it.joined.session }
            if (!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive()) {
                throw IllegalTransactionStateException(
                    "This DocumentSession belongs to the current Spring transaction, and no transaction is active on this thread. " +
                        "Call it from a @Transactional method (through its Spring proxy) or a TransactionTemplate, " +
                        "or open a session of your own from the DocumentStore.")
            }
            val dataSource = store.options.dataSource
            requireTransactionOn(dataSource)
            val opened = SessionOfTransaction(store, options, dataSource)
            // unbound while the transaction is suspended (REQUIRES_NEW) and once it is over
            TransactionSynchronizationManager.bindSynchronizedResource(this, opened)
            TransactionSynchronizationManager.registerSynchronization(opened)
            return opened.joined.session
        }

    // ---- what needs no transaction ----

    override val serializer: StoreSerializer get() = store.serializer

    /** Does nothing: the session ends with its transaction. */
    override fun close() {}

    override fun toString(): String = "TransactionBoundSession(${store.storeName})"

    // ---- the current session's reads ----

    override val tenantId: String get() = current.tenantId
    override val requestCount: Int get() = current.requestCount
    override var correlationId: String?
        get() = current.correlationId
        set(value) { current.correlationId = value }
    override var causationId: String?
        get() = current.causationId
        set(value) { current.causationId = value }

    override fun <T : Any> load(type: Class<T>, id: Any): T? = current.load(type, id)
    override fun <T : Any> loadMany(type: Class<T>, ids: Collection<*>): List<T> = current.loadMany(type, ids)
    override fun <T : Any> checkExists(type: Class<T>, id: Any): Boolean = current.checkExists(type, id)
    override fun versionFor(document: Any): UUID? = current.versionFor(document)
    override fun metadataFor(document: Any): DocumentMetadata? = current.metadataFor(document)
    override fun <T : Any> query(type: Class<T>, sql: String, vararg parameters: Any?): List<T?> = current.query(type, sql, *parameters)
    override fun <T : Any> query(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): List<T?> =
        current.query(type, placeholder, sql, *parameters)
    override fun <T : Any> query(type: Class<T>, sql: String, parameters: Map<String, *>): List<T?> = current.query(type, sql, parameters)
    override val advancedSql: AdvancedSql get() = current.advancedSql
    override fun nextSequenceValue(sequenceName: String): Int = current.nextSequenceValue(sequenceName)
    override fun nextSequenceValue(sequenceName: DbObjectName): Int = current.nextSequenceValue(sequenceName)
    override fun nextSequenceValueAsLong(sequenceName: String): Long = current.nextSequenceValueAsLong(sequenceName)
    override fun nextSequenceValueAsLong(sequenceName: DbObjectName): Long = current.nextSequenceValueAsLong(sequenceName)
    override fun createBatchQuery(): QueryBatch = current.createBatchQuery()
    override fun <T> queryByPlan(plan: QueryPlan<T>): T = current.queryByPlan(plan)

    // ---- the current session's writes ----

    override val events: EventStoreOperations get() = current.events
    override fun store(vararg documents: Any) = current.store(*documents)
    override fun store(documents: Collection<*>) = current.store(documents)
    override fun insert(vararg documents: Any) = current.insert(*documents)
    override fun insert(documents: Collection<*>) = current.insert(documents)
    override fun update(vararg documents: Any) = current.update(*documents)
    override fun update(documents: Collection<*>) = current.update(documents)
    override fun nextId(documentType: Class<*>): Long = current.nextId(documentType)
    override fun nextIntId(documentType: Class<*>): Int = current.nextIntId(documentType)
    override fun updateExpectedVersion(document: Any, version: UUID) = current.updateExpectedVersion(document, version)
    override fun updateRevision(document: Any, revision: Long) = current.updateRevision(document, revision)
    override fun tryUpdateRevision(document: Any, revision: Long) = current.tryUpdateRevision(document, revision)
    override fun delete(document: Any) = current.delete(document)
    override fun <T : Any> delete(type: Class<T>, id: Any) = current.delete(type, id)
    override fun hardDelete(document: Any) = current.hardDelete(document)
    override fun <T : Any> hardDelete(type: Class<T>, id: Any) = current.hardDelete(type, id)
    override fun <T : Any> patch(type: Class<T>, id: Any): PatchExpression<T> = current.patch(type, id)
    override fun queueOperation(operation: StorageOperation) = current.queueOperation(operation)
    override fun queueSqlCommand(sql: String, vararg parameters: Any?) = current.queueSqlCommand(sql, *parameters)
    override fun queueSqlCommand(placeholder: Char, sql: String, vararg parameters: Any?) = current.queueSqlCommand(placeholder, sql, *parameters)

    /**
     * Write what is queued now, in the current transaction and in one round trip, and commit nothing: for a later read
     * or statement of the same transaction that needs it. The commit makes this call by itself. A save that fails here
     * dooms the transaction, whatever its caller does with the exception.
     */
    override fun saveChanges() = current.saveChanges()

    // ---- the current session's settings and pending work ----

    override var lastModifiedBy: String?
        get() = current.lastModifiedBy
        set(value) { current.lastModifiedBy = value }
    override fun setHeader(key: String, value: Any?) = current.setHeader(key, value)
    override fun getHeader(key: String): Any? = current.getHeader(key)
    override val headers: Map<String, Any?> get() = current.headers
    override val concurrencyChecks: ConcurrencyChecks get() = current.concurrencyChecks
    override val listeners: MutableList<DocumentSessionListener> get() = current.listeners
    override fun addSaveListener(listener: DocumentSaveListener) = current.addSaveListener(listener)
    override val pendingChanges: PendingChanges get() = current.pendingChanges
    override fun eject(document: Any) = current.eject(document)
    override fun ejectAllOfType(type: Class<*>) = current.ejectAllOfType(type)
    override fun ejectAllPendingChanges() = current.ejectAllPendingChanges()
    override fun useIdentityMapFor(type: Class<*>) = current.useIdentityMapFor(type)
    override fun forTenant(tenantId: String): DocumentSession = current.forTenant(tenantId)
}
