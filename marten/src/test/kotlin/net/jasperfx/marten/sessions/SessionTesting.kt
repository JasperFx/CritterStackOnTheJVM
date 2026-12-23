package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.testing.Db
import java.io.PrintWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import javax.sql.DataSource

// The documents of the session tests, stored through the store's own document storage (#34): Target and Invoice with
// the default mapping, TenantNote with conjoined tenancy.
internal data class Target(val id: UUID = UUID.randomUUID(), var name: String = "", var number: Int = 0)
internal data class Invoice(val id: UUID = UUID.randomUUID(), var total: Int = 0)
internal data class TenantNote(val id: UUID = UUID.randomUUID(), var text: String = "")

/**
 * The store's storage for a type, counting how many upsert commands were written: one per save attempt of a stored
 * document. Registered in place of the storage it wraps.
 */
internal class CountingStorage<T : Any>(private val inner: DocumentStorage<T>) : DocumentStorage<T> by inner {
    val upsertsWritten = AtomicInteger()

    override fun upsert(document: T, tenantId: String): StorageOperation = counted(inner.upsert(document, tenantId))
    override fun upsert(document: T, tenantId: String, revision: Long): StorageOperation = counted(inner.upsert(document, tenantId, revision))

    private fun counted(operation: StorageOperation): StorageOperation = object : StorageOperation by operation {
        override fun configureCommand(builder: CommandBuilder) {
            upsertsWritten.incrementAndGet()
            operation.configureCommand(builder)
        }
    }
}

/** A store in a schema of its own with the three test documents registered, for one test class. */
internal class SessionTestStore(
    val schema: String,
    val dataSource: DataSource = TestDataSource(),
    configure: (StoreOptions.Builder) -> Unit = {},
) {
    val targetsTable = name("mt_doc_target")
    val invoicesTable = name("mt_doc_invoice")
    val notesTable = name("mt_doc_tenantnote")

    val store: DocumentStore = StoreOptions.builder(dataSource).databaseSchemaName(schema)
        .registerDocumentType(Target::class.java)
        .registerDocumentType(Invoice::class.java)
        .document(TenantNote::class.java) { it.multiTenanted() }
        .also(configure).buildStore()
    val targets = CountingStorage(store.documents.find(Target::class.java)!!)
    init {
        store.documents.register(targets)
    }
    private fun name(table: String) = DbObjectName(Identifier.of(schema), Identifier.of(table))

    /** Drop the schema and create everything the store is configured for. */
    fun reset(): SessionTestStore {
        StoreTesting.dropSchema(TestDataSource(), schema)
        store.storage.applyAllConfiguredChangesToDatabase()
        return this
    }

    fun rows(table: DbObjectName): Long =
        StoreTesting.scalarLong(TestDataSource(), SqlText().append("select count(*) from ").appendIdentifier(table).toString())

    /** The stored JSON of the row with [id] in [table], or null. */
    fun json(table: DbObjectName, id: UUID): String? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select data::text from ").appendIdentifier(table).append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from a DbObjectName and literals
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    /** Store [documents] and save, in a session of their own. */
    fun seed(vararg documents: Any) {
        store.lightweightSession().use { session ->
            for (document in documents) session.storeDocument(document)
            session.saveChanges()
        }
    }
}

/** The internal `store` of a session: the public one arrives with document storage. */
internal fun DocumentSession.storeDocument(document: Any) = (this as SessionImpl).storeDocument(document)

/**
 * A [DataSource] over ONE physical connection, handed out to one caller at a time and never closed by them. It makes
 * two things measurable: what a session sends on the wire, with no pool traffic in between, and whether a session
 * holds a connection between calls (asking for the connection while it is out fails).
 */
internal class SingleConnectionDataSource : DataSource, AutoCloseable {
    private val physical: Connection = DriverManager.getConnection(Db.url(), Db.props(TestDataSource.WITH_SESSION_TIMEOUT))
    private val inUse = AtomicBoolean()

    /** How many times the connection was handed out. */
    val checkouts = AtomicInteger()

    val isCheckedOut: Boolean get() = inUse.get()

    override fun getConnection(): Connection {
        if (!inUse.compareAndSet(false, true)) throw SQLException("the single connection is already checked out: something holds it")
        checkouts.incrementAndGet()
        val closed = AtomicBoolean()
        val isolationChanged = AtomicBoolean()
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "close" -> {
                    if (closed.compareAndSet(false, true)) {
                        // what a pool does with a returned connection. The isolation is tracked here and not asked of
                        // the driver, which would send a statement of its own and spoil the wire counts.
                        if (!physical.autoCommit) { physical.rollback(); physical.autoCommit = true }
                        if (isolationChanged.get()) physical.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
                        inUse.set(false)
                    }
                    null
                }
                "setTransactionIsolation" -> {
                    isolationChanged.set(true)
                    physical.transactionIsolation = args[0] as Int
                    null
                }
                "isClosed" -> closed.get()
                else -> try {
                    method.invoke(physical, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        } as Connection
    }

    override fun close() = physical.close()
    override fun getConnection(username: String?, password: String?): Connection = connection
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?) {}
    override fun setLoginTimeout(seconds: Int) {}
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = Logger.getLogger("session-tests")
    override fun <T : Any?> unwrap(iface: Class<T>): T = throw SQLException("not a wrapper")
    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}
