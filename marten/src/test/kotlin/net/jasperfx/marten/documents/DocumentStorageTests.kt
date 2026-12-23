package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.load
import net.jasperfx.marten.loadMany
import net.jasperfx.marten.sessions.SessionImpl
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

internal data class Ledger(val id: UUID = UUID.randomUUID(), var owner: String = "", var balance: Int = 0)
internal data class Memo(val id: String = "memo-" + UUID.randomUUID(), var text: String = "")
internal data class TenantLedger(val id: UUID = UUID.randomUUID(), var balance: Int = 0)
internal data class Unregistered(val id: UUID = UUID.randomUUID(), var text: String = "")
internal data class LateArrival(val id: UUID = UUID.randomUUID())
internal class Shadow { internal data class User(val id: UUID = UUID.randomUUID()) }

/**
 * The store's own document storage on a real table (#34): the table is created under the store's AutoCreate rule,
 * the upsert rides the unit of work's one composite, `load` and `loadMany` read it on lightweight and identity-map
 * sessions and in the batched query, with numeric revisions, conjoined tenancy, string ids and strong-typed ids.
 * Round trips are counted on the wire over one connection.
 */
class DocumentStorageTests : StoreContext<DocumentStorageFixture>(DocumentStorageFixture::class.java) {
    private val schema get() = fixture.schemaName

    /** The internal store at a revision: the public calls that name a revision are the next document issue. */
    private fun DocumentSession.storeAt(document: Any, revision: Long) = (this as SessionImpl).storeDocument(document, revision)

    private fun save(document: Any, tenant: String? = null, revision: Long = 0L) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use { it.storeAt(document, revision); it.saveChanges() }
    }

    private fun table(name: String) = DbObjectName(schema, name)

    private fun <R> row(table: String, id: Any, read: (java.sql.ResultSet) -> R): R? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select data::text, mt_version::text, mt_dotnet_type, mt_last_modified from ").appendIdentifier(table(table))
            .append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from a DbObjectName and literals
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) read(rs) else null }
        }
    }

    private fun version(table: String, id: Any): String? = row(table, id) { it.getString(2) }

    // ---------------------------------------------------------------- the table and AutoCreate

    @Test
    fun a_registered_types_table_is_created_with_the_stores_other_objects() {
        for (name in listOf("mt_doc_user", "mt_doc_ledger", "mt_doc_memo", "mt_doc_tenantledger", "mt_doc_order", "mt_doc_customer")) {
            assertTrue(StoreTesting.relationExists(TestDataSource(), schema, name), name)
        }
        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals(0L, StoreTesting.scalarLong(TestDataSource(),
            "select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ? and p.proname like 'mt\\_upsert\\_%'", schema),
            "Marten 10 has no per-document function, and neither has the store")
    }

    @Test
    fun an_unregistered_type_gets_the_default_mapping_and_its_table_on_first_use() {
        assertFalse(StoreTesting.relationExists(TestDataSource(), schema, "mt_doc_unregistered"))
        val document = Unregistered(text = "first use")
        save(document)
        assertTrue(StoreTesting.relationExists(TestDataSource(), schema, "mt_doc_unregistered"))
        assertEquals(document, store.querySession().use { it.load<Unregistered>(document.id) })
        assertEquals("$schema.mt_doc_unregistered", store.mappingFor(Unregistered::class.java).tableName.qualifiedName)
        assertTrue(store.storage.allObjects().any { it.identifier.name.value == "mt_doc_unregistered" }, "and it is one of the store's objects from then on")
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_store_that_may_not_change_the_schema_does_not_create_the_table() {
        val readOnly = fixture.options(TestDataSource()).autoCreate(AutoCreate.NONE).buildStore()
        val failure = assertThrows(Exception::class.java) { readOnly.querySession().use { it.load<LateArrival>(UUID.randomUUID()) } }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it.message?.contains("mt_doc_latearrival") == true }) { failure.toString() }
        assertFalse(StoreTesting.relationExists(TestDataSource(), schema, "mt_doc_latearrival"))
    }

    @Test
    fun two_types_cannot_share_a_table() {
        assertEquals("shadow_user", store.mappingFor(Shadow.User::class.java).alias)
        val refused = assertThrows(InvalidDocumentException::class.java) { store.mappingFor(Shadow_User::class.java) }
        assertTrue(refused.message!!.contains("mt_doc_shadow_user")) { refused.message }
    }

    @Test
    fun a_type_that_cannot_be_a_document_is_refused_when_it_is_first_used() {
        assertThrows(InvalidDocumentException::class.java) { store.querySession().use { it.load<NoIdentity>(UUID.randomUUID()) } }
    }

    // ---------------------------------------------------------------- the upsert

    @Test
    fun an_upsert_inserts_and_then_replaces_with_a_new_version_each_time() {
        val user = User(userName = "ada")
        save(user)
        val (json, firstVersion, type, modified) = row("mt_doc_user", user.id) { listOf(it.getString(1), it.getString(2), it.getString(3), it.getObject(4)) }!!
        assertEquals(store.serializer.toJson(user).length, (json as String).replace(" ", "").length, "the store serializer's JSON, as jsonb prints it")
        assertTrue(json.contains("\"userName\"")) { json }
        assertEquals(User::class.java.name, type, "mt_dotnet_type holds the JVM class name")
        assertNotNull(modified)

        save(user.copy(userName = "grace"))
        assertEquals("grace", store.querySession().use { it.load<User>(user.id) }!!.userName)
        assertNotEquals(firstVersion, version("mt_doc_user", user.id), "every write puts a new Guid version")
        assertEquals(1L, StoreTesting.scalarLong(TestDataSource(), "select count(*) from documents_storage.mt_doc_user where id = ?", user.id))
    }

    @Test
    fun a_document_changed_between_store_and_save_is_written_as_it_is_at_the_save() {
        val user = User(userName = "at store")
        store.lightweightSession().use { session ->
            session.store(user)
            user.userName = "at save"
            session.saveChanges()
        }
        assertEquals("at save", store.querySession().use { it.load<User>(user.id) }!!.userName)
    }

    @Test
    fun documents_of_several_types_and_an_sql_command_are_one_composite_and_one_commit() {
        save(User(userName = "warm-up"))
        val user = User(userName = "one"); val ledger = Ledger(owner = "ada", balance = 1); val memo = Memo(text = "m"); val order = Order(total = 5)
        store.lightweightSession("tenant-a").use { session ->
            session.store(user); session.store(ledger); session.store(memo); session.store(order)
            session.queueSqlCommand("update documents_storage.mt_doc_user set data = jsonb_set(data, '{userName}', to_jsonb(?::text)) where id = ?", "renamed", user.id)
            WireCounter().use { wire ->
                session.saveChanges()
                assertEquals(2, wire.roundTrips(), "the composite and the COMMIT:\n" + wire.messages().joinToString("\n"))
            }
            assertEquals(1, session.requestCount)
        }
        store.querySession("tenant-a").use { session ->
            WireCounter().use { wire ->
                val batch = session.createBatchQuery()
                val users = batch.load<User>(user.id)
                val ledgers = batch.loadMany<Ledger>(listOf(ledger.id, UUID.randomUUID()))
                val memos = batch.load<Memo>(memo.id)
                val orders = batch.load<Order>(order.id)
                batch.execute()
                assertEquals(1, wire.roundTrips(), "four reads of four tables, one composite")
                assertEquals("renamed", users.get()!!.userName)
                assertEquals(listOf(ledger), ledgers.get())
                assertEquals(memo, memos.get())
                assertEquals(order, orders.get())
            }
        }
    }

    // ---------------------------------------------------------------- numeric revisions

    @Test
    fun a_numeric_revision_goes_up_by_one_on_every_write() {
        val ledger = Ledger(owner = "ada")
        repeat(3) { save(ledger.copy(balance = it)) }
        assertEquals("3", version("mt_doc_ledger", ledger.id))
        assertEquals(2, store.querySession().use { it.load<Ledger>(ledger.id) }!!.balance)
    }

    @Test
    fun a_given_revision_is_written_as_it_is_and_only_over_a_lower_one() {
        val ledger = Ledger(owner = "ada")
        save(ledger, revision = 5)
        assertEquals("5", version("mt_doc_ledger", ledger.id), "a new row takes the given revision")
        save(ledger.copy(balance = 8), revision = 8)
        assertEquals("8", version("mt_doc_ledger", ledger.id))

        for (stale in listOf(8L, 3L)) {
            val refused = assertThrows(ConcurrencyException::class.java) { save(ledger.copy(balance = -1), revision = stale) }
            assertTrue(refused.message!!.contains(ledger.id.toString())) { refused.message }
        }
        assertEquals(8, store.querySession().use { it.load<Ledger>(ledger.id) }!!.balance)
        save(ledger.copy(balance = 9))
        assertEquals("9", version("mt_doc_ledger", ledger.id), "revision 0 is always the next one")
    }

    @Test
    fun a_refused_revision_fails_the_whole_unit_of_work() {
        val ledger = Ledger(owner = "ada"); save(ledger, revision = 4)
        val bystander = User(userName = "must not be written")
        store.lightweightSession().use { session ->
            session.store(bystander)
            session.storeAt(ledger.copy(balance = 1), 2)
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
            assertTrue(session.pendingChanges.hasOutstandingWork(), "the work is still pending after a failed save")
        }
        assertNull(store.querySession().use { it.load<User>(bystander.id) })
    }

    @Test
    fun a_revision_is_refused_for_a_type_without_numeric_revisions() {
        store.lightweightSession().use { session ->
            assertThrows(IllegalArgumentException::class.java) { session.storeAt(User(), 2) }
            assertThrows(IllegalArgumentException::class.java) { session.storeAt(Ledger(), -1) }
        }
    }

    // ---------------------------------------------------------------- conjoined tenancy

    @Test
    fun the_same_id_is_a_different_document_in_each_tenant() {
        val a = Memo(text = "for a"); val b = a.copy(text = "for b")
        save(a, tenant = "tenant-a"); save(b, tenant = "tenant-b")
        assertEquals(a, store.querySession("tenant-a").use { it.load<Memo>(a.id) })
        assertEquals(b, store.querySession("tenant-b").use { it.load<Memo>(a.id) })
        assertNull(store.querySession("tenant-c").use { it.load<Memo>(a.id) })
        assertNull(store.querySession().use { it.load<Memo>(a.id) }, "the default tenant is a tenant like any other")
        assertEquals(listOf(b), store.querySession("tenant-b").use { it.loadMany<Memo>(listOf(a.id, "memo-missing")) })

        val ledger = TenantLedger(balance = 1)
        save(ledger, tenant = "tenant-a"); save(ledger.copy(balance = 2), tenant = "tenant-a"); save(ledger.copy(balance = 7), tenant = "tenant-b")
        val revisions = StoreTesting.scalarLong(TestDataSource(),
            "select sum(mt_version * case tenant_id when 'tenant-a' then 10 else 1 end) from documents_storage.mt_doc_tenantledger where id = ?", ledger.id)
        assertEquals(21L, revisions, "tenant-a is at revision 2 and tenant-b at 1: each tenant's row has its own")
    }

    @Test
    fun a_session_for_another_tenant_writes_in_that_tenant() {
        val memo = Memo(text = "nested")
        store.lightweightSession("tenant-a").use { session ->
            session.forTenant("tenant-z").let { (it as SessionImpl).storeDocument(memo) }
            session.saveChanges()
        }
        assertEquals(memo, store.querySession("tenant-z").use { it.load<Memo>(memo.id) })
        assertNull(store.querySession("tenant-a").use { it.load<Memo>(memo.id) })
    }

    // ---------------------------------------------------------------- ids

    @Test
    fun string_ids_and_strong_typed_ids_load_one_and_many() {
        val orders = listOf(Order(total = 1), Order(total = 2)); val customer = Customer(CustomerCode("c-" + UUID.randomUUID()), "ada")
        store.lightweightSession().use { session -> orders.forEach { session.store(it) }; session.store(customer); session.saveChanges() }
        store.querySession().use { session ->
            assertEquals(orders[0], session.load<Order>(orders[0].id))
            assertEquals(orders.toSet(), session.loadMany<Order>(orders.map { it.id } + OrderId(UUID.randomUUID())).toSet())
            assertEquals("ada", session.load<Customer>(customer.id)!!.name)
            assertNull(session.load<Customer>(CustomerCode("nobody")))
            assertThrows(IllegalArgumentException::class.java) { session.load<Order>(orders[0].id.value) }
        }
        assertNotNull(row("mt_doc_order", orders[0].id.value) { it.getString(1) }, "the id column holds the wrapped value")
    }

    // ---------------------------------------------------------------- the identity map on the real storage

    @Test
    fun an_identity_session_returns_the_instance_it_stored_or_loaded_and_a_lightweight_session_does_not() {
        val order = Order(total = 3); val user = User(userName = "mapped")
        save(order); save(user)
        store.identitySession().use { session ->
            val first = session.load<Order>(order.id)
            WireCounter().use { wire ->
                assertSame(first, session.load<Order>(OrderId(order.id.value)), "an equal strong-typed id finds the tracked instance")
                assertSame(first, session.loadMany<Order>(listOf(order.id)).single())
                assertEquals(0, wire.roundTrips(), "and takes no round trip")
            }
            val stored = User(userName = "stored here")
            session.store(stored)
            assertSame(stored, session.load<User>(stored.id), "a stored document is tracked before it is saved")
        }
        store.lightweightSession().use { session ->
            assertNotSame(session.load<User>(user.id), session.load<User>(user.id))
        }
    }
}

/**
 * The shared store of [DocumentStorageTests], over ONE connection so that round trips are the session's own. The
 * schema is dropped and created once per run, when the store is first used.
 */
class DocumentStorageFixture : StoreFixture("documents_storage") {
    private val connection = SingleConnectionDataSource()

    override fun dataSource(): javax.sql.DataSource = connection

    /** The settings of the store on [dataSource], for a second store in the same schema. */
    internal fun options(dataSource: javax.sql.DataSource): StoreOptions.Builder =
        StoreOptions.builder(dataSource).databaseSchemaName(schemaName).also(::configure)

    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(User::class.java)
            .document(Ledger::class.java) { it.useNumericRevisions(true) }
            .document(Memo::class.java) { it.multiTenanted() }
            .document(TenantLedger::class.java) { it.multiTenanted().useNumericRevisions(true) }
            .registerDocumentType(Order::class.java)
            .registerDocumentType(Customer::class.java)
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
    }

    override fun close() {
        super.close()
        connection.close()
    }
}

@Suppress("ClassName") internal data class Shadow_User(val id: UUID = UUID.randomUUID())
