package net.jasperfx.marten.documents

import net.jasperfx.marten.ChangeSet
import net.jasperfx.marten.DocumentIdRequiredException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.NonExistentDocumentException
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.checkExists
import net.jasperfx.marten.delete
import net.jasperfx.marten.load
import net.jasperfx.marten.test.SessionRequests
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.AggregateFailureException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

internal class Part(var id: UUID = UUID(0L, 0L), var name: String = "")
internal class Bin(var id: String = "", var label: String = "")
internal class Shelf(var id: UUID = UUID(0L, 0L), var rows: Int = 0)
internal class TenantPart(var id: UUID = UUID(0L, 0L), var name: String = "")
internal class Stock(var id: UUID = UUID(0L, 0L), var count: Int = 0)

/**
 * The public session calls on a real table (#36), beyond what the compliance suites pin: `insert`, `update` and
 * `delete` within a tenant and on numeric revisions, what a failed save leaves behind, the identity map, the
 * listener callbacks, the pending change set, and the round trips counted on the wire over one connection.
 */
class DocumentSessionCallsTests : StoreContext<DocumentCallsFixture>(DocumentCallsFixture::class.java) {
    private fun table(name: String) = DbObjectName(fixture.schemaName, name)

    private fun column(table: String, column: String, id: UUID): String? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select ").appendIdentifier(Identifier.of(column)).append("::text from ").appendIdentifier(table(table))
            .append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun saved(vararg documents: Any, tenant: String? = null) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use { it.store(*documents); it.saveChanges() }
    }

    // ---------------------------------------------------------------- one unit of work, one round trip

    @Test
    fun an_insert_an_update_and_a_delete_of_several_types_are_one_round_trip() {
        val kept = Part(UUID.randomUUID(), "kept")
        val doomed = Bin("bin-" + UUID.randomUUID(), "doomed")
        saved(kept, doomed)

        val session = store.lightweightSession().also { resources.add(it) }
        session.insert(Part(name = "new"), Shelf(rows = 3))
        session.update(Part(kept.id, "renamed"))
        session.delete<Bin>(doomed.id)

        val requests = SessionRequests.during(session) {
            // pgJDBC sends BEGIN with the composite, so the unit of work is ONE round trip; the COMMIT is the second
            assertEquals(2, WireCounter.roundTripsOf { session.saveChanges() })
        }

        assertEquals(1, requests)
        assertEquals("renamed", store.querySession().use { it.load<Part>(kept.id) }!!.name)
        assertFalse(store.querySession().use { it.checkExists<Bin>(doomed.id) })
    }

    @Test
    fun check_exists_is_one_round_trip_and_reads_no_document() {
        val part = Part(UUID.randomUUID(), "there")
        saved(part)

        store.querySession().use { session ->
            val requests = SessionRequests.during(session) {
                assertEquals(1, WireCounter.roundTripsOf { assertTrue(session.checkExists<Part>(part.id)) })
            }
            assertEquals(1, requests)
        }
        assertTrue(sql.executedSql().contains("select exists(select 1 from"))
    }

    // ---------------------------------------------------------------- insert and update

    @Test
    fun an_insert_and_an_update_write_the_type_and_a_new_version() {
        val part = Part(UUID.randomUUID(), "first")
        store.lightweightSession().use { it.insert(part); it.saveChanges() }

        val inserted = column("mt_doc_part", "mt_version", part.id)
        assertEquals(Part::class.java.name, column("mt_doc_part", "mt_dotnet_type", part.id))
        assertNotNull(column("mt_doc_part", "mt_last_modified", part.id))

        store.lightweightSession().use { it.update(Part(part.id, "second")); it.saveChanges() }

        assertNotEquals(inserted, column("mt_doc_part", "mt_version", part.id))
        assertTrue(column("mt_doc_part", "data", part.id)!!.contains("second"))
    }

    @Test
    fun on_numeric_revisions_an_insert_writes_revision_1_and_an_update_the_next() {
        val stock = Stock(UUID.randomUUID(), 1)
        store.lightweightSession().use { it.insert(stock); it.saveChanges() }
        assertEquals("1", column("mt_doc_stock", "mt_version", stock.id))

        store.lightweightSession().use { it.update(Stock(stock.id, 2)); it.saveChanges() }
        store.lightweightSession().use { it.update(Stock(stock.id, 3)); it.saveChanges() }
        assertEquals("3", column("mt_doc_stock", "mt_version", stock.id))

        store.lightweightSession().use { session ->
            session.insert(Stock(stock.id, 99))
            val refused = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
            assertEquals(Stock::class.java, refused.documentType)
            assertEquals(stock.id, refused.id)
        }
        assertEquals("3", column("mt_doc_stock", "mt_version", stock.id))
    }

    @Test
    fun the_two_refusals_name_the_type_and_the_id() {
        val part = Part(UUID.randomUUID(), "stored")
        saved(part)

        store.lightweightSession().use { session ->
            session.insert(Part(part.id, "again"))
            val refused = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
            assertEquals(Part::class.java, refused.documentType)
            assertEquals(part.id, refused.id)
            assertEquals("Document already exists ${Part::class.java.name}: ${part.id}", refused.message)
        }

        val missing = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.update(Part(missing, "nowhere"))
            val refused = assertThrows(NonExistentDocumentException::class.java) { session.saveChanges() }
            assertEquals(Part::class.java, refused.documentType)
            assertEquals(missing, refused.id)
            assertEquals("Nonexistent document ${Part::class.java.name}: $missing", refused.message)
        }
    }

    @Test
    fun a_refused_save_writes_nothing_and_keeps_its_work_for_another_try() {
        val stored = Part(UUID.randomUUID(), "stored")
        saved(stored)
        val bystander = Part(UUID.randomUUID(), "bystander")
        val duplicate = Part(stored.id, "duplicate")

        store.lightweightSession().use { session ->
            session.store(bystander)
            session.insert(duplicate)
            assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }

            assertFalse(store.querySession().use { it.checkExists<Part>(bystander.id) }, "the whole unit of work rolled back")
            assertTrue(session.pendingChanges.hasOutstandingWork())

            session.eject(duplicate)
            session.saveChanges()
        }

        assertTrue(store.querySession().use { it.checkExists<Part>(bystander.id) })
        assertEquals("stored", store.querySession().use { it.load<Part>(stored.id) }!!.name)
    }

    @Test
    fun two_refusals_in_one_save_are_reported_together() {
        val stored = Part(UUID.randomUUID(), "stored")
        saved(stored)

        store.lightweightSession().use { session ->
            session.insert(Part(stored.id, "duplicate"))
            session.update(Part(UUID.randomUUID(), "missing"))

            val failed = assertThrows(AggregateFailureException::class.java) { session.saveChanges() }
            assertTrue(failed.failures.any { it is DocumentAlreadyExistsException })
            assertTrue(failed.failures.any { it is NonExistentDocumentException })
        }
    }

    @Test
    fun an_update_of_a_document_with_no_id_is_refused_at_the_call() {
        store.lightweightSession().use { session ->
            val refused = assertThrows(DocumentIdRequiredException::class.java) { session.update(Part(name = "no id")) }
            assertTrue(refused.message!!.contains("cannot be updated"), refused.message)
            assertFalse(session.pendingChanges.hasOutstandingWork())
        }
    }

    // ---------------------------------------------------------------- delete

    @Test
    fun delete_given_an_id_in_place_of_a_document_names_the_other_call() {
        store.lightweightSession().use { session ->
            val refused = assertThrows(IllegalArgumentException::class.java) { session.delete(UUID.randomUUID()) }
            assertTrue(refused.message!!.contains("delete(Type.class, id)"), refused.message)
            assertThrows(IllegalArgumentException::class.java) { session.delete("bin-1") }
            assertFalse(session.pendingChanges.hasOutstandingWork())
        }
    }

    @Test
    fun a_delete_by_id_never_reads_the_document() {
        val part = Part(UUID.randomUUID(), "unread")
        saved(part)

        store.lightweightSession().use { session ->
            session.delete<Part>(part.id)
            assertEquals(0, session.requestCount)
            session.saveChanges()
            assertEquals(1, session.requestCount)
        }
        assertNull(store.querySession().use { it.load<Part>(part.id) })
    }

    // ---------------------------------------------------------------- conjoined tenancy

    @Test
    fun insert_update_delete_and_check_exists_stay_inside_the_sessions_tenant() {
        val id = UUID.randomUUID()
        store.lightweightSession("red").use { it.insert(TenantPart(id, "red's")); it.saveChanges() }
        // the same id is another document in another tenant, so this is no duplicate
        store.lightweightSession("blue").use { it.insert(TenantPart(id, "blue's")); it.saveChanges() }

        store.lightweightSession("green").use { session ->
            session.update(TenantPart(id, "green has none"))
            assertThrows(NonExistentDocumentException::class.java) { session.saveChanges() }
        }
        assertFalse(store.querySession("green").use { it.checkExists<TenantPart>(id) })

        store.lightweightSession("red").use { it.update(TenantPart(id, "red's, updated")); it.saveChanges() }
        store.lightweightSession("blue").use { it.delete<TenantPart>(id); it.saveChanges() }

        assertEquals("red's, updated", store.querySession("red").use { it.load<TenantPart>(id) }!!.name)
        assertTrue(store.querySession("red").use { it.checkExists<TenantPart>(id) })
        assertFalse(store.querySession("blue").use { it.checkExists<TenantPart>(id) })
    }

    // ---------------------------------------------------------------- the identity map and the change set

    @Test
    fun a_written_document_is_its_sessions_instance_and_a_deleted_one_leaves_the_map() {
        store.identitySession().use { session ->
            val inserted = Part(name = "inserted")
            session.insert(inserted)
            assertSame(inserted, session.load<Part>(inserted.id), "answered by the map, before anything is saved")
            session.saveChanges()

            val updated = Part(inserted.id, "updated")
            session.update(updated)
            assertSame(updated, session.load<Part>(inserted.id))
            session.saveChanges()

            session.delete(updated)
            // out of the map, and not deleted yet: the database answers
            val reloaded = session.load<Part>(inserted.id)
            assertNotNull(reloaded)
            assertTrue(reloaded !== updated)
            session.saveChanges()
        }
    }

    @Test
    fun the_pending_change_set_says_what_each_call_queued() {
        store.lightweightSession().use { session ->
            val inserted = Part(name = "inserted")
            val stored = Part(name = "stored")
            val updated = Part(UUID.randomUUID(), "updated")
            val deletedId = "bin-" + UUID.randomUUID()
            val doomed = Shelf(UUID.randomUUID(), 1)
            session.insert(inserted)
            session.store(stored)
            session.update(updated)
            session.delete<Bin>(deletedId)
            session.delete(doomed)

            val pending = session.pendingChanges
            assertEquals(listOf<Any>(inserted), pending.inserted())
            assertEquals(listOf<Any>(stored, updated), pending.updated())
            assertEquals(listOf(Bin::class.java to deletedId, Shelf::class.java to doomed.id), pending.deleted().map { it.documentType() to it.id() })
            assertEquals(3, pending.operationsFor(Part::class.java).size)
        }
    }

    @Test
    fun a_collection_is_stored_element_by_element_and_a_null_in_it_is_refused() {
        val parts = listOf(Part(name = "a"), Part(name = "b"))
        store.lightweightSession().use { session ->
            session.store(parts)
            assertEquals(2, session.pendingChanges.updated().size)
            session.saveChanges()

            assertThrows(IllegalArgumentException::class.java) { session.store(listOf(Part(name = "c"), null)) }
        }
        assertTrue(store.querySession().use { it.checkExists<Part>(parts[1].id) })
    }

    // ---------------------------------------------------------------- listeners

    @Test
    fun the_added_and_loaded_callbacks_arrive_with_the_id_and_the_document() {
        val events = ArrayList<String>()
        val listener = object : DocumentSessionListener {
            override fun documentAddedForStorage(id: Any, document: Any) { events.add("added ${(document as Part).name} $id") }
            override fun documentLoaded(id: Any, document: Any) { events.add("loaded ${(document as Part).name} $id") }
            override fun afterCommit(session: DocumentSession, commit: ChangeSet) { events.add("committed") }
        }
        val options = SessionOptions.builder().listener(listener).build()

        val stored = Part(name = "stored")
        val inserted = Part(name = "inserted")
        store.openSession(options).use { session ->
            session.store(stored)
            session.insert(inserted)
            // the id was assigned before the callback
            assertEquals(listOf("added stored ${stored.id}", "added inserted ${inserted.id}"), events)
            session.saveChanges()
            session.update(Part(stored.id, "updated"))
            session.saveChanges()
        }
        assertEquals(listOf("committed", "added updated ${stored.id}", "committed"), events.drop(2))

        events.clear()
        store.openSession(options).use { session ->
            session.load<Part>(stored.id)
            session.load<Part>(UUID.randomUUID())
            session.loadMany(Part::class.java, listOf(inserted.id, UUID.randomUUID()))
            val batch = session.createBatchQuery()
            batch.load(Part::class.java, stored.id)
            batch.execute()
        }
        assertEquals(listOf("loaded updated ${stored.id}", "loaded inserted ${inserted.id}", "loaded updated ${stored.id}"), events)
    }

    @Test
    fun a_document_the_identity_map_answers_is_not_reported_as_loaded() {
        val part = Part(UUID.randomUUID(), "once")
        saved(part)
        var loads = 0
        val options = SessionOptions.builder().tracking(net.jasperfx.marten.DocumentTracking.IDENTITY_ONLY)
            .listener(object : DocumentSessionListener {
                override fun documentLoaded(id: Any, document: Any) { loads++ }
            }).build()

        store.openSession(options).use { session ->
            session.load<Part>(part.id)
            session.load<Part>(part.id)
            session.loadMany(Part::class.java, listOf(part.id, part.id))
        }

        assertEquals(1, loads)
    }

    @Test
    fun load_many_gives_a_document_once_however_often_its_id_is_asked_for() {
        val part = Part(UUID.randomUUID(), "once")
        saved(part)

        assertEquals(1, store.querySession().use { it.loadMany(Part::class.java, listOf(part.id, part.id, part.id)) }.size)
        store.identitySession().use { session ->
            session.load<Part>(part.id)
            assertEquals(1, session.loadMany(Part::class.java, listOf(part.id, part.id)).size, "answered by the identity map")
        }
    }
}

/**
 * The shared store of [DocumentSessionCallsTests] and [DocumentIdAssignmentTests], over ONE connection so that
 * round trips are the session's own. The schema is dropped and created once per run, when the store is first used.
 */
class DocumentCallsFixture : StoreFixture("documents_calls") {
    private val connection = SingleConnectionDataSource()

    override fun dataSource(): javax.sql.DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(Part::class.java)
            .registerDocumentType(Bin::class.java)
            .registerDocumentType(Shelf::class.java)
            .document(TenantPart::class.java) { it.multiTenanted() }
            .document(Stock::class.java) { it.useNumericRevisions(true) }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
    }
}
