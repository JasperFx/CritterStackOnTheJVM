package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestDatabase
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StorageOperation
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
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

/** The three documents of the session tests on [options]. */
internal fun registerSessionDocuments(options: StoreOptions.Builder) {
    options.registerDocumentType(Target::class.java)
        .registerDocumentType(Invoice::class.java)
        .document(TenantNote::class.java) { it.multiTenanted() }
}

/**
 * The shared store of one session test class, in a schema of its own with the three test documents registered: a
 * [StoreFixture] of the test-support module (#35), which a test class takes by extending
 * `StoreContext<ItsFixture>`. The schema is dropped and created once per run, when the store is first used.
 */
abstract class SessionsFixture protected constructor(schema: String) : StoreFixture(schema) {
    internal val targetsTable = name("mt_doc_target")
    internal val invoicesTable = name("mt_doc_invoice")
    internal val notesTable = name("mt_doc_tenantnote")

    /** The storage of [Target], counting the upserts written. */
    internal lateinit var targets: CountingStorage<Target>

    override fun configure(options: StoreOptions.Builder) = registerSessionDocuments(options)

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDatabase.current().dataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        targets = CountingStorage(store.documents.find(Target::class.java)!!)
        store.documents.register(targets)
    }

    private fun name(table: String) = DbObjectName(Identifier.of(schemaName), Identifier.of(table))

    internal fun rows(table: DbObjectName): Long =
        StoreTesting.scalarLong(TestDatabase.current().dataSource(), SqlText().append("select count(*) from ").appendIdentifier(table).toString())

    /** The stored JSON of the row with [id] in [table], or null. */
    internal fun json(table: DbObjectName, id: UUID): String? = TestDatabase.current().dataSource().connection.use { conn ->
        val sql = SqlText().append("select data::text from ").appendIdentifier(table).append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from a DbObjectName and literals
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    /** Store [documents] and save, in a session of their own. */
    internal fun seed(vararg documents: Any) {
        store.lightweightSession().use { session ->
            for (document in documents) session.storeDocument(document)
            session.saveChanges()
        }
    }
}

/** Another store in [schema] with the three test documents registered and [configure]'s settings. Nothing is dropped. */
internal fun sessionStore(
    schema: String,
    dataSource: DataSource = TestDatabase.current().dataSource(),
    configure: (StoreOptions.Builder) -> Unit = {},
): DocumentStore = StoreOptions.builder(dataSource).databaseSchemaName(schema).also(::registerSessionDocuments).also(configure).buildStore()

/** The internal `store` of a session: the public one arrives with document storage. */
internal fun DocumentSession.storeDocument(document: Any) = (this as SessionImpl).storeDocument(document)
