package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.marten.storage.ExtendedObjectsFeature
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Db
import java.io.PrintWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import javax.sql.DataSource

// The documents of the session tests. Document mapping is the next node's (`snapshot-documents`); these are stored
// through TestDocumentStorage, the test-only implementation of the seam sessions are built against.
internal data class Target(val id: UUID = UUID.randomUUID(), var name: String = "", var number: Int = 0)
internal data class Invoice(val id: UUID = UUID.randomUUID(), var total: Int = 0)
internal data class TenantNote(val id: UUID = UUID.randomUUID(), var text: String = "")

/**
 * A test-only [DocumentStorage]: a table of (`tenant_id`, `id`, `data`), JSON through the store's serializer, the
 * tenant in the key when [conjoined]. Its table is registered on the store as an extra schema object.
 */
internal class TestDocumentStorage<T : Any>(
    override val documentType: Class<T>,
    val table: DbObjectName,
    private val serializer: StoreSerializer,
    private val conjoined: Boolean,
    private val idOf: (T) -> UUID,
) : DocumentStorage<T> {
    override val featureType: Class<*> get() = ExtendedObjectsFeature::class.java

    /** How many upsert commands were written: one per save attempt of a stored document. */
    val upsertsWritten = AtomicInteger()

    override fun identity(document: T): Any = idOf(document)

    override fun loadHandler(id: Any, tenantId: String): QueryHandler<T> = object : QueryHandler<T> {
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("select data::text from ").appendIdentifier(table).append(" where id = ").appendParameter(id as UUID)
            if (conjoined) builder.append(" and tenant_id = ").appendParameter(tenantId)
        }

        override fun handle(rs: ResultSet, index: Int): T? = if (rs.next()) serializer.fromJson(rs.getString(1), documentType) else null
    }

    override fun loadManyHandler(ids: Collection<Any>, tenantId: String): QueryHandler<List<T>> = object : QueryHandler<List<T>> {
        override fun configureCommand(builder: CommandBuilder) {
            val values: Array<String?> = ids.map { it.toString() }.toTypedArray()
            builder.append("select data::text from ").appendIdentifier(table).append(" where id = any(").appendParameter(values).append("::uuid[])")
            if (conjoined) builder.append(" and tenant_id = ").appendParameter(tenantId)
        }

        override fun handle(rs: ResultSet, index: Int): List<T> {
            val documents = ArrayList<T>()
            while (rs.next()) documents.add(serializer.fromJson(rs.getString(1), documentType))
            return documents
        }
    }

    override fun upsert(document: T, tenantId: String): StorageOperation = object : StorageOperation {
        override fun configureCommand(builder: CommandBuilder) {
            upsertsWritten.incrementAndGet()
            builder.append("insert into ").appendIdentifier(table).append(" (tenant_id, id, data) values (")
                .appendParameter(tenantId).append(", ").appendParameter(idOf(document)).append(", ").appendJsonb(serializer.toJson(document))
            if (conjoined) builder.append(") on conflict (tenant_id, id)") else builder.append(") on conflict (id)")
            builder.append(" do update set data = excluded.data")
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (result.updateCount != 1L) failures.add(CommandException("upsert into $table affected ${result.updateCount} rows", null))
        }
    }

    companion object {
        fun table(name: DbObjectName, conjoined: Boolean): Table {
            val table = Table(name)
            if (conjoined) table.addColumn("tenant_id", "varchar").asPrimaryKey() else table.addColumn("tenant_id", "varchar").notNull()
            table.addColumn("id", "uuid").asPrimaryKey()
            table.addColumn("data", "jsonb").notNull()
            return table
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
        .addSchemaObject(TestDocumentStorage.table(targetsTable, false))
        .addSchemaObject(TestDocumentStorage.table(invoicesTable, false))
        .addSchemaObject(TestDocumentStorage.table(notesTable, true))
        .also(configure).buildStore()

    val targets = TestDocumentStorage(Target::class.java, targetsTable, store.serializer, false) { it.id }
    val invoices = TestDocumentStorage(Invoice::class.java, invoicesTable, store.serializer, false) { it.id }
    val notes = TestDocumentStorage(TenantNote::class.java, notesTable, store.serializer, true) { it.id }

    init {
        store.documents.register(targets)
        store.documents.register(invoices)
        store.documents.register(notes)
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
