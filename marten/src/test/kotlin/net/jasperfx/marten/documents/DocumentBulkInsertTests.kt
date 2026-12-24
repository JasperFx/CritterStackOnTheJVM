package net.jasperfx.marten.documents

import net.jasperfx.marten.BulkInsertMode
import net.jasperfx.marten.CorrelationIdMetadata
import net.jasperfx.marten.CreatedAtMetadata
import net.jasperfx.marten.DocumentIdRequiredException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.LastModifiedByMetadata
import net.jasperfx.marten.SoftDeletedMetadata
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.Version
import net.jasperfx.marten.delete
import net.jasperfx.marten.load
import net.jasperfx.marten.storage.DocumentBulkLoader
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.Phase
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.ArrayList
import java.util.Random
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

private val NIL = UUID(0L, 0L)

/** Marten's test `Target`, cut to what these tests read: an id of its own, a number that is never negative, and some text. */
internal class BulkTarget(var id: UUID = NIL, var number: Int = 0, var name: String = "", var date: Instant = Instant.EPOCH, var tags: List<String> = emptyList()) {
    companion object {
        /** Marten's `Target.GenerateRandomData`: every document has its id. */
        fun generateRandomData(count: Int): List<BulkTarget> {
            val random = Random()
            return (1..count).map {
                BulkTarget(UUID.randomUUID(), random.nextInt(1000), "target " + random.nextInt(100_000),
                    Instant.ofEpochSecond(1_700_000_000L + random.nextInt(10_000_000)), listOf("a" + random.nextInt(10), "b" + random.nextInt(10)))
            }
        }
    }
}

internal open class BulkUser(var id: UUID = NIL, var userName: String = "")
internal class BulkAdminUser(id: UUID = NIL, userName: String = "", var region: String = "") : BulkUser(id, userName)
internal class BulkSuperUser(id: UUID = NIL, userName: String = "", var role: String = "") : BulkUser(id, userName)
internal class BulkGuestUser(id: UUID = NIL, userName: String = "") : BulkUser(id, userName)
internal class BulkIssue(var id: UUID = NIL, var title: String = "")
internal class BulkCompany(var id: UUID = NIL, var name: String = "")

/** Marten's `VersionedBulkDoc : IVersioned`. */
internal class VersionedBulkDoc(var id: UUID = NIL, var name: String = "", @Version var version: UUID = NIL)

/** Marten's `RevisionedBulkDoc : IRevisioned`. */
internal class RevisionedBulkDoc(var id: UUID = NIL, var name: String = "", @Version var version: Int = 0)

/** A revision held in a `long`: a `bigint` column. */
internal class LongRevisionedBulkDoc(var id: UUID = NIL, var name: String = "", @Version var version: Long = 0L)

internal class BulkGuidDoc(var id: UUID = NIL, var name: String = "")
internal class BulkIntDoc(var id: Int = 0, var name: String = "")
internal class BulkLongDoc(var id: Long = 0L, var name: String = "")
internal class BulkStringDoc(var id: String = "", var name: String = "")
internal class BulkDayDoc(var id: LocalDate = LocalDate.of(1, 1, 1), var name: String = "")
internal data class BulkTicketNo(val value: Int)
internal class BulkTicket(var id: BulkTicketNo = BulkTicketNo(0), var name: String = "")
@JvmInline internal value class BulkBadgeId(val value: UUID)
internal class BulkBadge(var id: BulkBadgeId = BulkBadgeId(NIL), var name: String = "")
internal class BulkSoftDeleteDoc(var id: UUID = NIL, var name: String = "", @SoftDeletedMetadata var deleted: Boolean = false)
internal open class BulkShop(var id: UUID = NIL, var name: String = "")
internal class BulkCoffeeShop(id: UUID = NIL, name: String = "", var roast: String = "") : BulkShop(id, name)

/** Immutable: the store cannot give it an id. */
internal data class BulkReceipt(val id: UUID = NIL, val total: Int = 0)

/** The columns a session fills, and the time of the insert. */
internal class BulkAudited(
    var id: UUID = NIL,
    var name: String = "",
    @CorrelationIdMetadata var correlationId: String? = null,
    @LastModifiedByMetadata var lastModifiedBy: String? = null,
    @CreatedAtMetadata var createdAt: Instant? = null,
)

/** A type nothing registers and no test's store has seen. */
internal class BulkStranger(var id: UUID = NIL, var name: String = "")

/** Counts every callback but `executing`: a bulk insert must make none of them. */
internal class OtherCallbacks : StoreObserver {
    val calls = AtomicInteger()
    val statements = ArrayList<String>()
    override fun executing(sql: String) { synchronized(statements) { statements.add(sql) } }
    override fun commandStarted(kind: CommandKind) { calls.incrementAndGet() }
    override fun phaseStarted(phase: Phase, attempt: Int) { calls.incrementAndGet() }
    override fun flushed(kind: CommandKind, pages: Int, operations: Int) { calls.incrementAndGet() }
    override fun committed(kind: CommandKind, attempts: Int, nanos: Long) { calls.incrementAndGet() }
    override fun attemptFailed(kind: CommandKind, attempt: Int, outcome: Outcome, failure: Throwable) { calls.incrementAndGet() }
    override fun commandFailed(kind: CommandKind, attempts: Int, outcome: Outcome, failure: Throwable) { calls.incrementAndGet() }
}

/**
 * Bulk insert through `COPY` (#40, `docs/marten/BULK_INSERT.md`).
 *
 * The first part is Marten's tests by name: `DocumentDbTests/Writing/bulk_loading.cs`, the bug tests beside it
 * (`Bug_187`, `Bug_382`, `Bug_621`, `Bug_980`) and CoreTests' `closed_shape_bulk_loader_tests`. Where Marten counts
 * with `Query<T>().CountAsync()` these count the rows with SQL, since there is no query model yet. The `_async` twins
 * have the same bodies in Marten 10 and the JVM has one blocking path, so each pair is one test here. The tests that
 * are not ported are listed, with the reason, in `docs/marten/BULK_INSERT.md`.
 *
 * The second part is the JVM's own: the row against the row `store` writes, the ids, the transaction, the four modes
 * on each kind of table, and what a bulk insert leaves alone.
 */
class DocumentBulkInsertTests : OneOffConfigurationsContext("documents_bulk_insert") {
    private var source: DataSource? = null

    override fun dataSource(): DataSource = source ?: super.dataSource()

    private fun table(name: String) = DbObjectName(schemaName, name)

    private fun scalar(sql: SqlText, vararg parameters: Any?): Any? = TestDataSource().connection.use { conn ->
        conn.prepareStatement(sql.toString()).use { ps -> // sql-gate: text written by SqlText in a test from identifiers and literals; values are bound
            Db.bind(conn, ps, parameters)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getObject(1) else null }
        }
    }

    private fun rows(name: String): Int = (scalar(SqlText().append("select count(*) from ").appendIdentifier(table(name))) as Number).toInt()

    private fun rowsOfTenant(name: String, tenant: String): Int =
        (scalar(SqlText().append("select count(*) from ").appendIdentifier(table(name)).append(" where tenant_id = ?"), tenant) as Number).toInt()

    private fun rowsOfDocType(name: String, alias: String): Int =
        (scalar(SqlText().append("select count(*) from ").appendIdentifier(table(name)).append(" where mt_doc_type = ?"), alias) as Number).toInt()

    private fun rowsWithoutLastModified(name: String): Int =
        (scalar(SqlText().append("select count(*) from ").appendIdentifier(table(name)).append(" where mt_last_modified is null")) as Number).toInt()

    /** The row with [id] as JSON, without the two columns that differ between any two writes: the Guid version and the times. */
    private fun row(name: String, id: Any): String? = scalar(
        SqlText().append("select (to_jsonb(d) - 'mt_version' - 'mt_last_modified' - 'mt_created_at')::text from ").appendIdentifier(table(name))
            .append(" as d where d.id = ?"), id) as String?

    private fun column(name: String, column: String, id: Any): Any? = scalar(
        SqlText().append("select ").appendIdentifier(net.jasperfx.weasel.Identifier.of(column)).append(" from ").appendIdentifier(table(name))
            .append(" where id = ?"), id)

    private fun number(id: UUID): Int? = store.querySession().use { it.load<BulkTarget>(id)?.number }

    // ================================================================ Marten: DocumentDbTests/Writing/bulk_loading.cs

    @Test
    fun load_with_ignore_duplicates() {
        val data1 = BulkTarget.generateRandomData(100)
        store.bulkInsert(data1)

        val data2 = BulkTarget.generateRandomData(50)
        // rigging up data2 so 5 of its values would be getting lost
        for (i in 0 until 5) {
            data2[i].id = data1[i].id
            data2[i].number = -1
        }

        store.bulkInsert(data2, BulkInsertMode.IGNORE_DUPLICATES)

        assertEquals(data1.size + data2.size - 5, rows("mt_doc_bulktarget"))
        for (i in 0 until 5) assertTrue(number(data1[i].id)!! >= 0)
    }

    @Test
    fun load_with_multiple_batches() {
        val data = BulkTarget.generateRandomData(100)

        store.bulkInsert(data, BulkInsertMode.INSERTS_ONLY, 15)

        assertEquals(data.size, rows("mt_doc_bulktarget"))
        assertNotNull(session.load<BulkTarget>(data[0].id))
        // 100 documents at 15 a copy: six full ones and the ten that are left
        assertEquals(7, sql.statements().count { it.startsWith("COPY ") })
    }

    @Test
    fun load_with_overwrite_duplicates() {
        val data1 = BulkTarget.generateRandomData(100)
        store.bulkInsert(data1)

        val data2 = BulkTarget.generateRandomData(50)
        // rigging up data2 so 5 of its values would be getting lost
        for (i in 0 until 5) {
            data2[i].id = data1[i].id
            data2[i].number = -1
        }

        store.bulkInsert(data2, BulkInsertMode.OVERWRITE_EXISTING)

        assertEquals(data1.size + data2.size - 5, rows("mt_doc_bulktarget"))
        // values were overwritten
        for (i in 0 until 5) assertEquals(-1, number(data1[i].id))
        assertEquals(0, rowsWithoutLastModified("mt_doc_bulktarget"))
    }

    @Test
    fun load_with_small_batch() {
        val data = BulkTarget.generateRandomData(100)

        store.bulkInsert(data, BulkInsertMode.INSERTS_ONLY, 500)

        assertEquals(data.size, rows("mt_doc_bulktarget"))
        assertNotNull(session.load<BulkTarget>(data[0].id))
    }

    @Test
    fun load_with_small_batch_and_ignore_duplicates_smoke_test() {
        val data = BulkTarget.generateRandomData(100)

        store.bulkInsert(data, BulkInsertMode.IGNORE_DUPLICATES)

        assertEquals(data.size, rows("mt_doc_bulktarget"))
        assertNotNull(session.load<BulkTarget>(data[0].id))
        assertEquals(0, rowsWithoutLastModified("mt_doc_bulktarget"))
    }

    @Test
    fun load_with_small_batch_and_overwrites_smoke_test() {
        val data = BulkTarget.generateRandomData(100)

        store.bulkInsert(data, BulkInsertMode.OVERWRITE_EXISTING)

        assertEquals(data.size, rows("mt_doc_bulktarget"))
        assertNotNull(session.load<BulkTarget>(data[0].id))
    }

    @Test
    fun load_across_multiple_tenants_async() {
        storeOptions { it.allDocumentsAreMultiTenanted() }
        val data = BulkTarget.generateRandomData(100)
        val tenant1 = "tenant_1"
        val tenant2 = "tenant_2"

        store.bulkInsert(tenant1, data, BulkInsertMode.OVERWRITE_EXISTING)
        store.bulkInsert(tenant2, data, BulkInsertMode.OVERWRITE_EXISTING)

        assertEquals(data.size * 2, rows("mt_doc_bulktarget"))
        assertEquals(data.size, rowsOfTenant("mt_doc_bulktarget", tenant1))
        assertEquals(data.size, rowsOfTenant("mt_doc_bulktarget", tenant2))
        store.querySession(tenant1).use { assertNotNull(it.load<BulkTarget>(data[0].id)) }
        store.querySession(tenant2).use { assertNotNull(it.load<BulkTarget>(data[0].id)) }
    }

    @Test
    fun can_bulk_insert_mixed_list_of_objects() {
        val documents = arrayOf<Any>(BulkUser(), BulkUser(), BulkIssue(), BulkIssue(), BulkCompany(), BulkCompany())

        store.bulkInsert(documents.asList())

        assertEquals(2, rows("mt_doc_bulkuser"))
        assertEquals(2, rows("mt_doc_bulkissue"))
        assertEquals(2, rows("mt_doc_bulkcompany"))
    }

    /** Marten's goes through `BulkInsertDocumentsAsync`, which on the JVM is the same call: the documents arrive in another order here. */
    @Test
    fun can_bulk_insert_mixed_list_of_objects_by_objects() {
        val documents: List<Any> = listOf(BulkUser(), BulkIssue(), BulkCompany(), BulkUser(), BulkIssue(), BulkCompany())

        store.bulkInsert(documents)

        assertEquals(2, rows("mt_doc_bulkuser"))
        assertEquals(2, rows("mt_doc_bulkissue"))
        assertEquals(2, rows("mt_doc_bulkcompany"))
        // one copy for each table, whatever the order the documents came in
        assertEquals(3, sql.statements().count { it.startsWith("COPY ") })
    }

    @Test
    fun can_bulk_insert_soft_deletable_documents_when_using_overwrite_mode() {
        storeOptions { it.document(BulkUser::class.java) { m -> m.softDeletedWithIndex() } }
        val documents = listOf<Any>(BulkUser(), BulkUser())

        store.bulkInsert(documents, BulkInsertMode.OVERWRITE_EXISTING)

        assertEquals(2, rows("mt_doc_bulkuser"))
    }

    @Test
    fun overwrite_if_version_matches_respects_expected_version() {
        val initial1 = VersionedBulkDoc(UUID.randomUUID(), "one")
        val initial2 = VersionedBulkDoc(UUID.randomUUID(), "two")
        store.bulkInsert(listOf(initial1, initial2))

        val stored1 = store.querySession().use { it.load<VersionedBulkDoc>(initial1.id)!! }
        val stored2 = store.querySession().use { it.load<VersionedBulkDoc>(initial2.id)!! }
        assertNotEquals(NIL, stored1.version)
        assertNotEquals(NIL, stored2.version)

        val update1 = VersionedBulkDoc(stored1.id, "one-updated", stored1.version)
        val update2 = VersionedBulkDoc(stored2.id, "two-updated", UUID.randomUUID())
        store.bulkInsert(listOf(update1, update2), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)

        val result1 = store.querySession().use { it.load<VersionedBulkDoc>(stored1.id)!! }
        val result2 = store.querySession().use { it.load<VersionedBulkDoc>(stored2.id)!! }
        assertEquals("one-updated", result1.name)
        assertNotEquals(stored1.version, result1.version)
        assertEquals("two", result2.name)
        assertEquals(stored2.version, result2.version)
    }

    @Test
    fun overwrite_if_version_matches_respects_expected_revision() {
        val initial1 = RevisionedBulkDoc(UUID.randomUUID(), "one")
        val initial2 = RevisionedBulkDoc(UUID.randomUUID(), "two")
        store.bulkInsert(listOf(initial1, initial2))

        val stored1 = store.querySession().use { it.load<RevisionedBulkDoc>(initial1.id)!! }
        val stored2 = store.querySession().use { it.load<RevisionedBulkDoc>(initial2.id)!! }
        assertTrue(stored1.version > 0)
        assertTrue(stored2.version > 0)

        val update1 = RevisionedBulkDoc(stored1.id, "one-updated", stored1.version)
        val update2 = RevisionedBulkDoc(stored2.id, "two-updated", stored2.version + 1)
        store.bulkInsert(listOf(update1, update2), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)

        assertEquals("one-updated", store.querySession().use { it.load<RevisionedBulkDoc>(stored1.id)!!.name })
        assertEquals("two", store.querySession().use { it.load<RevisionedBulkDoc>(stored2.id)!!.name })
    }

    // ================================================================ Marten: DocumentDbTests/Bugs

    /** `Bug_187_not_assigning_id_in_BulkInsert_Tests`. */
    @Test
    fun does_indeed_assign_the_id_during_bulk_insert() {
        val docs = List(50) { BulkIntDoc() }

        store.bulkInsert(docs)

        assertEquals(50, rows("mt_doc_bulkintdoc"))
        assertEquals(50, docs.map { it.id }.filter { it > 0 }.distinct().size)
    }

    /** `Bug_382_bulk_insert_that_causes_multiple_batches`, without its duplicated field, which waits for `document-indexes-search`. */
    @Test
    fun load_with_batch_larger_than_batch_size_and_overwrite_existing_on_empty_database() {
        val data = BulkTarget.generateRandomData(11)

        store.bulkInsert(data, BulkInsertMode.OVERWRITE_EXISTING, 10)

        assertEquals(data.size, rows("mt_doc_bulktarget"))
    }

    /** `Bug_621_bulk_insert_with_optimistic_concurrency`. */
    @Test
    fun can_do_a_bulk_insert() {
        val targets = BulkTarget.generateRandomData(1000)
        storeOptions { it.document(BulkTarget::class.java) { m -> m.useOptimisticConcurrency(true) } }

        store.bulkInsert(targets)

        assertEquals(1000, rows("mt_doc_bulktarget"))
    }

    /** `Bug_980_bulk_insert_with_subclass`. */
    @Test
    fun can_do_a_bulk_insert_against_the_parent() {
        storeOptions { it.document(BulkUser::class.java) { m -> m.addSubClass(BulkAdminUser::class.java).addSubClass(BulkSuperUser::class.java) } }
        val users = listOf<BulkUser>(BulkAdminUser(userName = "foo"), BulkSuperUser(userName = "bar"), BulkSuperUser(userName = "myergen"))

        store.bulkInsert(users)

        val mapping = store.mappingFor(BulkUser::class.java)
        assertEquals(1, rowsOfDocType("mt_doc_bulkuser", mapping.aliasFor(BulkAdminUser::class.java)))
        assertEquals(2, rowsOfDocType("mt_doc_bulkuser", mapping.aliasFor(BulkSuperUser::class.java)))
        store.querySession().use { query ->
            assertEquals("foo", query.load<BulkAdminUser>(users[0].id)!!.userName)
            assertTrue(query.load<BulkUser>(users[1].id) is BulkSuperUser)
        }
    }

    /** `Bug_980_bulk_insert_with_subclass`. */
    @Test
    fun can_do_a_bulk_insert_against_the_child_type() {
        storeOptions { it.document(BulkUser::class.java) { m -> m.addSubClass(BulkAdminUser::class.java).addSubClass(BulkSuperUser::class.java) } }
        val users = listOf(BulkSuperUser(userName = "bar"), BulkSuperUser(userName = "myergen"), BulkSuperUser(userName = "else"), BulkSuperUser(userName = "more"))

        store.bulkInsert(users)

        assertEquals(4, rowsOfDocType("mt_doc_bulkuser", store.mappingFor(BulkUser::class.java).aliasFor(BulkSuperUser::class.java)))
    }

    // ================================================================ Marten: CoreTests closed_shape_bulk_loader_tests

    @Test
    fun bulk_insert_round_trips_guid_id_docs() {
        val docs = (0 until 50).map { BulkGuidDoc(UUID.randomUUID(), "row-$it") }

        store.bulkInsert(docs)

        assertEquals(50, rows("mt_doc_bulkguiddoc"))
        assertEquals("row-0", store.querySession().use { it.load<BulkGuidDoc>(docs[0].id)!!.name })
    }

    @Test
    fun bulk_insert_auto_assigns_hilo_int_ids() {
        val docs = (0 until 25).map { BulkIntDoc(name = "int-$it") }

        store.bulkInsert(docs)

        // every document should have a positive id assigned
        assertTrue(docs.all { it.id > 0 })
        assertEquals(25, docs.map { it.id }.distinct().size)
        assertEquals(25, rows("mt_doc_bulkintdoc"))
    }

    @Test
    fun bulk_insert_into_soft_delete_table_defaults_to_alive() {
        storeOptions { it.document(BulkSoftDeleteDoc::class.java) { m -> m.softDeleted() } }
        val docs = listOf(BulkSoftDeleteDoc(UUID.randomUUID(), "alive-1"), BulkSoftDeleteDoc(UUID.randomUUID(), "alive-2"))

        store.bulkInsert(docs)

        // every row is alive
        assertEquals(2, (scalar(SqlText().append("select count(*) from ").appendIdentifier(table("mt_doc_bulksoftdeletedoc"))
            .append(" where mt_deleted = false and mt_deleted_at is null")) as Number).toInt())
        assertFalse(store.querySession().use { it.load<BulkSoftDeleteDoc>(docs[0].id)!!.deleted })
    }

    @Test
    fun bulk_insert_supports_hierarchical_root_polymorphic() {
        storeOptions { it.document(BulkShop::class.java) { m -> m.addSubClass(BulkCoffeeShop::class.java) } }
        val docs = listOf(BulkShop(UUID.randomUUID(), "plain"), BulkCoffeeShop(UUID.randomUUID(), "Blue Bottle", "dark"))

        store.bulkInsert(docs)

        assertEquals(2, rows("mt_doc_bulkshop"))
        assertEquals(1, rowsOfDocType("mt_doc_bulkshop", store.mappingFor(BulkShop::class.java).aliasFor(BulkCoffeeShop::class.java)))
        assertEquals("dark", store.querySession().use { it.load<BulkCoffeeShop>(docs[1].id)!!.roast })
        assertNull(store.querySession().use { it.load<BulkCoffeeShop>(docs[0].id) })
    }

    // ================================================================ the JVM's own: the row

    /**
     * One document of [make] is stored through a session, its row read and removed, and another of [make] is
     * bulk-inserted: the two rows must be equal. Two objects, so nothing the save left on the first reaches the second.
     */
    private fun assertBulkRowEqualsStoredRow(tableName: String, tenant: String?, id: Any, make: () -> Any) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use { it.store(make()); it.saveChanges() }
        val stored = row(tableName, id)
        assertNotNull(stored)
        scalar(SqlText().append("delete from ").appendIdentifier(table(tableName)).append(" where id = ? returning 1"), id)

        if (tenant == null) store.bulkInsert(listOf(make())) else store.bulkInsert(tenant, listOf(make()))

        assertEquals(stored, row(tableName, id))
        assertNotNull(column(tableName, "mt_last_modified", id))
    }

    @Test
    fun a_bulk_inserted_row_is_the_row_store_writes_apart_from_the_version_and_the_time() {
        storeOptions {
            it.document(BulkUser::class.java) { m -> m.addSubClass(BulkAdminUser::class.java).addSubClass(BulkSuperUser::class.java) }
                .document(BulkCompany::class.java) { m -> m.multiTenanted() }
                .document(BulkSoftDeleteDoc::class.java) { m -> m.softDeleted() }
                .document(BulkAudited::class.java) { m -> m.metadata { md -> md.causationId().enabled(true); md.headers().enabled(true) } }
        }

        val id = UUID.randomUUID()
        val date = Instant.ofEpochSecond(1_766_000_000L)
        assertBulkRowEqualsStoredRow("mt_doc_bulktarget", null, id) { BulkTarget(id, 7, "a target", date, listOf("a", "b")) }
        assertBulkRowEqualsStoredRow("mt_doc_bulkcompany", "tenant \"one\"", id) { BulkCompany(id, "Société Générale ☕") }
        assertBulkRowEqualsStoredRow("mt_doc_bulkuser", null, id) { BulkAdminUser(id, "root", "eu") }
        val base = UUID.randomUUID()
        assertBulkRowEqualsStoredRow("mt_doc_bulkuser", null, base) { BulkUser(base, "base") }
        assertBulkRowEqualsStoredRow("mt_doc_bulksoftdeletedoc", null, id) { BulkSoftDeleteDoc(id, "kept") }
        // a document that carries values in the members a session fills: both writes empty them
        assertBulkRowEqualsStoredRow("mt_doc_bulkaudited", null, id) { BulkAudited(id, "audited", "carried", "carried too") }
        assertNull(scalar(SqlText().append("select data ->> 'correlationId' from ").appendIdentifier(table("mt_doc_bulkaudited")).append(" where id = ?"), id))
        assertBulkRowEqualsStoredRow("mt_doc_revisionedbulkdoc", null, id) { RevisionedBulkDoc(id, "first") }
        assertEquals(1, (column("mt_doc_revisionedbulkdoc", "mt_version", id) as Number).toInt())
        assertBulkRowEqualsStoredRow("mt_doc_longrevisionedbulkdoc", null, id) { LongRevisionedBulkDoc(id, "first") }
        assertEquals(1L, (column("mt_doc_longrevisionedbulkdoc", "mt_version", id) as Number).toLong())
        assertBulkRowEqualsStoredRow("mt_doc_versionedbulkdoc", null, id) { VersionedBulkDoc(id, "versioned") }
        assertBulkRowEqualsStoredRow("mt_doc_bulkstringdoc", null, "clé/ключ 🗝") { BulkStringDoc("clé/ключ 🗝", "text id") }
        assertBulkRowEqualsStoredRow("mt_doc_bulkdaydoc", null, LocalDate.of(2026, 12, 24)) { BulkDayDoc(LocalDate.of(2026, 12, 24), "a day") }
        assertBulkRowEqualsStoredRow("mt_doc_bulklongdoc", null, 5_000_000L) { BulkLongDoc(5_000_000L, "a long") }
        assertBulkRowEqualsStoredRow("mt_doc_bulkintdoc", null, 7_000_000) { BulkIntDoc(7_000_000, "an int") }
    }

    @Test
    fun the_time_of_a_bulk_insert_is_the_servers_and_one_for_the_whole_call() {
        val data = BulkTarget.generateRandomData(40)

        store.bulkInsert(data, BulkInsertMode.INSERTS_ONLY, 10)

        assertEquals(1, (scalar(SqlText().append("select count(distinct mt_last_modified) from ").appendIdentifier(table("mt_doc_bulktarget"))) as Number).toInt())
        // the overwrite moves it, again to one time
        store.bulkInsert(data, BulkInsertMode.OVERWRITE_EXISTING, 10)
        assertEquals(1, (scalar(SqlText().append("select count(distinct mt_last_modified) from ").appendIdentifier(table("mt_doc_bulktarget"))) as Number).toInt())
    }

    @Test
    fun a_document_larger_than_the_copy_buffer_and_text_of_every_plane_arrive_whole() {
        val big = BulkTarget(UUID.randomUUID(), 1, "x".repeat(400_000) + " \"quoted\" \\ back\tslash\nline é ジ 𝄞", tags = listOf("\u0001", "'", ""))
        val small = BulkTarget(UUID.randomUUID(), 2, "")

        store.bulkInsert(listOf(big, small))

        val loaded = store.querySession().use { it.load<BulkTarget>(big.id)!! }
        assertEquals(big.name, loaded.name)
        assertEquals(big.tags, loaded.tags)
        assertEquals("", store.querySession().use { it.load<BulkTarget>(small.id)!!.name })
    }

    // ================================================================ the JVM's own: ids

    @Test
    fun an_unassigned_id_of_every_kind_the_store_assigns_gets_one_in_every_mode() {
        for (mode in BulkInsertMode.entries) {
            storeOptions { }
            val guids = List(3) { BulkGuidDoc(name = "g$it") }
            val ints = List(3) { BulkIntDoc(name = "i$it") }
            val longs = List(3) { BulkLongDoc(name = "l$it") }
            val wrapped = List(3) { BulkTicket(name = "w$it") }
            val badges = List(3) { BulkBadge(name = "b$it") }

            store.bulkInsert(guids + ints + longs + wrapped + badges, mode)

            assertEquals(3, guids.map { it.id }.filter { it != NIL }.distinct().size, "$mode")
            assertEquals(listOf(1, 2, 3), ints.map { it.id }, "$mode")
            assertEquals(listOf(1L, 2L, 3L), longs.map { it.id }, "$mode")
            assertEquals(listOf(1, 2, 3), wrapped.map { it.id.value }, "$mode")
            assertEquals(3, badges.map { it.id.value }.filter { it != NIL }.distinct().size, "$mode")
            assertEquals(3, rows("mt_doc_bulkguiddoc"), "$mode")
            assertEquals(3, rows("mt_doc_bulkintdoc"), "$mode")
            assertEquals(3, rows("mt_doc_bulklongdoc"), "$mode")
            assertEquals(3, rows("mt_doc_bulkticket"), "$mode")
            assertEquals(3, rows("mt_doc_bulkbadge"), "$mode")
            store.querySession().use { query ->
                assertEquals("g0", query.load<BulkGuidDoc>(guids[0].id)!!.name)
                assertEquals("i2", query.load<BulkIntDoc>(3)!!.name)
                assertEquals("w1", query.load<BulkTicket>(BulkTicketNo(2))!!.name)
                assertEquals("b1", query.load<BulkBadge>(badges[1].id)!!.name)
            }
        }
    }

    @Test
    fun a_bulk_insert_and_a_session_draw_their_numbers_from_one_sequence() {
        val first = List(5) { BulkIntDoc(name = "bulk") }
        store.bulkInsert(first)
        val stored = BulkIntDoc(name = "stored")
        store.lightweightSession().use { it.store(stored); it.saveChanges() }
        val second = List(5) { BulkIntDoc(name = "bulk") }
        store.bulkInsert(second, BulkInsertMode.OVERWRITE_EXISTING)

        assertEquals((1..11).toList(), (first + stored + second).map { it.id })
        assertEquals(11, rows("mt_doc_bulkintdoc"))
    }

    @Test
    fun an_id_the_caller_gave_is_kept_whatever_its_kind() {
        val text = BulkStringDoc("given", "text")
        val day = BulkDayDoc(LocalDate.of(2027, 1, 2), "day")
        val number = BulkLongDoc(700L, "number")

        store.bulkInsert(listOf(text, day, number))

        store.querySession().use { query ->
            assertEquals("text", query.load<BulkStringDoc>("given")!!.name)
            assertEquals("day", query.load<BulkDayDoc>(LocalDate.of(2027, 1, 2))!!.name)
            assertEquals("number", query.load<BulkLongDoc>(700L)!!.name)
        }
    }

    @Test
    fun an_immutable_document_with_no_id_is_refused_as_store_refuses_it_and_nothing_is_written() {
        val good = BulkGuidDoc(UUID.randomUUID(), "good")
        storeOptions { it.registerDocumentType(BulkGuidDoc::class.java).registerDocumentType(BulkReceipt::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()

        val fromStore = assertThrows(DocumentIdRequiredException::class.java) { store.lightweightSession().use { it.store(BulkReceipt(total = 3)) } }
        val fromBulk = assertThrows(DocumentIdRequiredException::class.java) { store.bulkInsert(listOf(good, BulkReceipt(total = 3))) }

        assertEquals(fromStore.message, fromBulk.message)
        assertEquals(0, rows("mt_doc_bulkguiddoc"))
        assertEquals(0, rows("mt_doc_bulkreceipt"))
        // with its id, the immutable document loads like any other
        val receipt = BulkReceipt(UUID.randomUUID(), 9)
        store.bulkInsert(listOf(receipt))
        assertEquals(receipt, store.querySession().use { it.load<BulkReceipt>(receipt.id) })
    }

    // ================================================================ the JVM's own: the table

    @Test
    fun a_type_the_store_has_not_seen_gets_its_table_before_the_copy() {
        storeOptions { }
        assertNull(scalar(SqlText().append("select 1 from pg_tables where schemaname = ? and tablename = ?"), schemaName, "mt_doc_bulkstranger"))

        store.bulkInsert(listOf(BulkStranger(name = "new here")), BulkInsertMode.IGNORE_DUPLICATES)

        assertEquals(1, rows("mt_doc_bulkstranger"))
        val statements = sql.statements()
        assertTrue(statements.indexOfFirst { it.startsWith("COPY ") } >= 0)
    }

    @Test
    fun under_auto_create_none_a_missing_table_fails_the_call_and_nothing_is_created() {
        storeOptions { it.autoCreate(AutoCreate.NONE) }

        val failure = assertThrows(CommandException::class.java) { store.bulkInsert(listOf(BulkStranger(name = "no table"))) }

        // the table is missing (42P01), or its whole schema (3F000): nothing was created for the call
        assertTrue((failure.cause as SQLException).sqlState in setOf("42P01", "3F000"))
        assertNull(scalar(SqlText().append("select 1 from pg_tables where schemaname = ? and tablename = ?"), schemaName, "mt_doc_bulkstranger"))
    }

    @Test
    fun a_sub_class_nobody_registered_is_refused_as_store_refuses_it() {
        storeOptions { it.document(BulkUser::class.java) { m -> m.addSubClass(BulkAdminUser::class.java) } }

        assertThrows(InvalidDocumentException::class.java) { store.bulkInsert(listOf(BulkAdminUser(userName = "in"), BulkGuestUser(userName = "out"))) }

        assertEquals(0, rows("mt_doc_bulkuser"))
    }

    // ================================================================ the JVM's own: the four modes on each kind of table

    private class Shape(val name: String, val tableName: String, val tenant: String?, val configure: (StoreOptions.Builder) -> Unit,
        val make: (UUID, String) -> Any, val nameOf: (DocumentSession, UUID) -> String?)

    private val shapes = listOf(
        Shape("plain", "mt_doc_bulkguiddoc", null, { }, { id, name -> BulkGuidDoc(id, name) }, { s, id -> s.load<BulkGuidDoc>(id)?.name }),
        Shape("conjoined", "mt_doc_bulkguiddoc", "tenant_a", { it.document(BulkGuidDoc::class.java) { m -> m.multiTenanted() } },
            { id, name -> BulkGuidDoc(id, name) }, { s, id -> s.load<BulkGuidDoc>(id)?.name }),
        Shape("hierarchy", "mt_doc_bulkshop", null, { it.document(BulkShop::class.java) { m -> m.addSubClass(BulkCoffeeShop::class.java) } },
            { id, name -> BulkCoffeeShop(id, name, "light") }, { s, id -> s.load<BulkCoffeeShop>(id)?.name }),
        Shape("soft-deleted", "mt_doc_bulksoftdeletedoc", null, { it.document(BulkSoftDeleteDoc::class.java) { m -> m.softDeleted() } },
            { id, name -> BulkSoftDeleteDoc(id, name) }, { s, id -> s.load<BulkSoftDeleteDoc>(id)?.name }),
    )

    private fun insert(shape: Shape, documents: List<Any>, mode: BulkInsertMode) {
        if (shape.tenant == null) store.bulkInsert(documents, mode, 7) else store.bulkInsert(shape.tenant, documents, mode, 7)
    }

    private fun nameOf(shape: Shape, id: UUID): String? =
        (if (shape.tenant == null) store.lightweightSession() else store.lightweightSession(shape.tenant)).use { shape.nameOf(it, id) }

    @ParameterizedTest
    @EnumSource(BulkInsertMode::class)
    fun each_mode_on_a_plain_table_a_conjoined_one_a_hierarchy_and_a_soft_deleted_type(mode: BulkInsertMode) {
        for (shape in shapes) {
            storeOptions { shape.configure(it) }
            val ids = List(25) { UUID.randomUUID() }
            // into an empty table every mode loads everything
            insert(shape, ids.take(20).map { shape.make(it, "first") }, mode)
            assertEquals(20, rows(shape.tableName), "${shape.name} $mode")

            // five stored ids again, and five new ones
            val second = ids.subList(15, 25).map { shape.make(it, "second") }
            when (mode) {
                BulkInsertMode.INSERTS_ONLY -> {
                    val failure = assertThrows(DocumentAlreadyExistsException::class.java) { insert(shape, second, mode) }
                    assertFalse(failure.message!!.contains(ids[15].toString()), "the message never holds an id")
                    assertEquals(20, rows(shape.tableName), "${shape.name}: a refused call leaves nothing")
                    assertNull(nameOf(shape, ids[24]))
                    assertEquals("first", nameOf(shape, ids[15]))
                }
                BulkInsertMode.IGNORE_DUPLICATES, BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES -> {
                    // none of these types has a version member, so nothing stored is overwritten
                    insert(shape, second, mode)
                    assertEquals(25, rows(shape.tableName), "${shape.name} $mode")
                    assertEquals("first", nameOf(shape, ids[15]), "${shape.name} $mode")
                    assertEquals("second", nameOf(shape, ids[24]), "${shape.name} $mode")
                }
                BulkInsertMode.OVERWRITE_EXISTING -> {
                    insert(shape, second, mode)
                    assertEquals(25, rows(shape.tableName), "${shape.name} $mode")
                    assertEquals("second", nameOf(shape, ids[15]), "${shape.name} $mode")
                    assertEquals("second", nameOf(shape, ids[24]), "${shape.name} $mode")
                    assertEquals("first", nameOf(shape, ids[0]), "${shape.name} $mode")
                }
            }
            if (shape.tenant != null) {
                // the same ids under another tenant are other documents, in every mode
                store.bulkInsert("tenant_b", second, mode, 7)
                assertEquals(10, rowsOfTenant(shape.tableName, "tenant_b"), "$mode")
                assertEquals(if (mode == BulkInsertMode.INSERTS_ONLY) 20 else 25, rowsOfTenant(shape.tableName, "tenant_a"), "$mode")
            }
        }
    }

    @Test
    fun the_default_tenant_form_writes_the_default_tenant_and_a_single_tenanted_table_ignores_the_tenant() {
        storeOptions { it.document(BulkCompany::class.java) { m -> m.multiTenanted() } }

        store.bulkInsert(listOf(BulkCompany(name = "default")))
        store.bulkInsert("north", listOf(BulkCompany(name = "north"), BulkIssue(title = "anyone's")))

        assertEquals(1, rowsOfTenant("mt_doc_bulkcompany", "*DEFAULT*"))
        assertEquals(1, rowsOfTenant("mt_doc_bulkcompany", "north"))
        assertEquals(1, rows("mt_doc_bulkissue"))
    }

    @Test
    fun overwriting_a_soft_deleted_document_brings_it_back_and_ignoring_it_leaves_it_deleted() {
        storeOptions { it.document(BulkSoftDeleteDoc::class.java) { m -> m.softDeleted() } }
        val one = BulkSoftDeleteDoc(UUID.randomUUID(), "one")
        val two = BulkSoftDeleteDoc(UUID.randomUUID(), "two")
        store.bulkInsert(listOf(one, two))
        store.lightweightSession().use { it.delete<BulkSoftDeleteDoc>(one.id); it.delete<BulkSoftDeleteDoc>(two.id); it.saveChanges() }

        store.bulkInsert(listOf(BulkSoftDeleteDoc(one.id, "one again")), BulkInsertMode.IGNORE_DUPLICATES)
        store.bulkInsert(listOf(BulkSoftDeleteDoc(two.id, "two again")), BulkInsertMode.OVERWRITE_EXISTING)

        assertEquals(true, column("mt_doc_bulksoftdeletedoc", "mt_deleted", one.id))
        assertEquals(false, column("mt_doc_bulksoftdeletedoc", "mt_deleted", two.id))
        assertNull(column("mt_doc_bulksoftdeletedoc", "mt_deleted_at", two.id))
        assertEquals("two again", store.querySession().use { it.load<BulkSoftDeleteDoc>(two.id)!!.name })
    }

    @Test
    fun an_overwrite_empties_the_columns_a_session_filled_and_keeps_the_time_of_the_insert() {
        val audited = BulkAudited(UUID.randomUUID(), "by a session")
        store.lightweightSession().use { it.correlationId = "trace-1"; it.lastModifiedBy = "someone"; it.store(audited); it.saveChanges() }
        assertEquals("trace-1", column("mt_doc_bulkaudited", "correlation_id", audited.id))
        val created = column("mt_doc_bulkaudited", "mt_created_at", audited.id)

        // the document carries a session's values in its members, as a load would give them: no session takes part
        // in a bulk insert, so the columns get none, and the members are emptied first, as store empties them
        val carried = BulkAudited(audited.id, "by a bulk insert", "from an earlier load", "someone else")
        store.bulkInsert(listOf(carried), BulkInsertMode.OVERWRITE_EXISTING)

        assertNull(column("mt_doc_bulkaudited", "correlation_id", audited.id))
        assertNull(column("mt_doc_bulkaudited", "last_modified_by", audited.id))
        assertEquals(created, column("mt_doc_bulkaudited", "mt_created_at", audited.id))
        assertNull(carried.correlationId)
        assertNull(carried.lastModifiedBy)
        assertEquals("{\"id\": \"${audited.id}\", \"name\": \"by a bulk insert\"}", scalar(SqlText()
            .append("select (data - 'correlationId' - 'lastModifiedBy' - 'createdAt')::text from ").appendIdentifier(table("mt_doc_bulkaudited"))
            .append(" where id = ?"), audited.id))
        assertNull(scalar(SqlText().append("select data ->> 'correlationId' from ").appendIdentifier(table("mt_doc_bulkaudited")).append(" where id = ?"), audited.id))
    }

    // ================================================================ the JVM's own: versions

    @Test
    fun the_version_member_holds_the_stored_version_after_the_call_and_not_before_it_commits() {
        val doc = VersionedBulkDoc(UUID.randomUUID(), "versioned")
        val revisioned = RevisionedBulkDoc(UUID.randomUUID(), "revisioned")
        val long = LongRevisionedBulkDoc(UUID.randomUUID(), "long")

        store.bulkInsert(listOf(doc, revisioned, long))

        assertEquals(column("mt_doc_versionedbulkdoc", "mt_version", doc.id), doc.version)
        assertEquals(1, revisioned.version)
        assertEquals(1L, long.version)
        // the JSON holds the member as it was when the row was written, as after a store
        assertEquals(NIL.toString(), scalar(SqlText().append("select data ->> 'version' from ").appendIdentifier(table("mt_doc_versionedbulkdoc"))
            .append(" where id = ?"), doc.id))

        // a call that fails leaves the member alone
        val again = VersionedBulkDoc(doc.id, "again")
        assertThrows(DocumentAlreadyExistsException::class.java) { store.bulkInsert(listOf(again)) }
        assertEquals(NIL, again.version)
    }

    /** Marten 10.7.0 gives every bulk-written row revision 1, also over a higher stored one; so does the JVM (#40, decision 7). */
    @Test
    fun an_overwrite_puts_the_revision_back_to_one_as_marten_does() {
        val doc = RevisionedBulkDoc(UUID.randomUUID(), "first")
        store.lightweightSession().use { s ->
            s.store(doc); s.saveChanges()
            doc.name = "second"; doc.version = 0; s.store(doc); s.saveChanges()
            doc.name = "third"; doc.version = 0; s.store(doc); s.saveChanges()
        }
        assertEquals(3, (column("mt_doc_revisionedbulkdoc", "mt_version", doc.id) as Number).toInt())

        store.bulkInsert(listOf(RevisionedBulkDoc(doc.id, "overwritten")), BulkInsertMode.OVERWRITE_EXISTING)

        assertEquals(1, (column("mt_doc_revisionedbulkdoc", "mt_version", doc.id) as Number).toInt())
        // and a matching overwrite-if-version-matches does the same
        store.lightweightSession().use { s -> val loaded = s.load<RevisionedBulkDoc>(doc.id)!!; loaded.version = 0; s.store(loaded); s.saveChanges() }
        store.bulkInsert(listOf(RevisionedBulkDoc(doc.id, "matched", 2)), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)
        assertEquals(1, (column("mt_doc_revisionedbulkdoc", "mt_version", doc.id) as Number).toInt())
        assertEquals("matched", store.querySession().use { it.load<RevisionedBulkDoc>(doc.id)!!.name })
    }

    @Test
    fun overwrite_if_version_matches_skips_a_stale_document_silently_and_inserts_a_new_one() {
        val stored = LongRevisionedBulkDoc(UUID.randomUUID(), "stored")
        store.bulkInsert(listOf(stored))
        val fresh = LongRevisionedBulkDoc(UUID.randomUUID(), "new")

        store.bulkInsert(listOf(LongRevisionedBulkDoc(stored.id, "stale", 5L), LongRevisionedBulkDoc(UUID.randomUUID(), "no version"), fresh),
            BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)

        assertEquals("stored", store.querySession().use { it.load<LongRevisionedBulkDoc>(stored.id)!!.name })
        assertEquals("new", store.querySession().use { it.load<LongRevisionedBulkDoc>(fresh.id)!!.name })
        assertEquals(3, rows("mt_doc_longrevisionedbulkdoc"))
    }

    @Test
    fun without_a_version_column_overwrite_if_version_matches_is_overwrite_existing() {
        storeOptions { it.document(BulkGuidDoc::class.java) { m -> m.metadata { md -> md.disableInformationalFields() } } }
        val doc = BulkGuidDoc(UUID.randomUUID(), "first")
        store.bulkInsert(listOf(doc), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)

        store.bulkInsert(listOf(BulkGuidDoc(doc.id, "second")), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)

        assertEquals("second", store.querySession().use { it.load<BulkGuidDoc>(doc.id)!!.name })
        assertFalse(sql.executedSql().contains("mt_expected_version"))
    }

    // ================================================================ the JVM's own: the transaction

    @Test
    fun a_failure_in_a_later_batch_or_a_later_table_leaves_nothing_and_the_documents_keep_their_ids() {
        val existing = BulkIssue(UUID.randomUUID(), "already there")
        store.bulkInsert(listOf(existing))
        val targets = List(30) { BulkGuidDoc(name = "t$it") }
        val issues = List(9) { BulkIssue(UUID.randomUUID(), "i$it") } + BulkIssue(existing.id, "the duplicate")

        // three batches of targets go in, then the issues' last batch meets the stored id
        val failure = assertThrows(DocumentAlreadyExistsException::class.java) { store.bulkInsert(targets + issues, BulkInsertMode.INSERTS_ONLY, 4) }

        assertEquals(BulkIssue::class.java, failure.documentType)
        assertEquals(0, rows("mt_doc_bulkguiddoc"))
        assertEquals(1, rows("mt_doc_bulkissue"))
        assertTrue(targets.all { it.id != NIL })
        // the same documents go in once the duplicate is gone
        store.bulkInsert(targets + issues.dropLast(1), BulkInsertMode.INSERTS_ONLY, 4)
        assertEquals(30, rows("mt_doc_bulkguiddoc"))
        assertEquals(10, rows("mt_doc_bulkissue"))
    }

    @Test
    fun a_document_that_cannot_be_written_part_of_the_way_through_cancels_the_copy_and_leaves_nothing() {
        val source = SingleConnectionDataSource(TestDataSource())
        try {
            this.source = source
            storeOptions { it.registerDocumentType(BulkStringDoc::class.java) }
            store.bulkInsert(listOf(BulkStringDoc("warm", "up")))
            // an id with a NUL character is refused by the server in the middle of the copy stream
            val documents = (0 until 20).map { BulkStringDoc("id-$it", "n") } + BulkStringDoc("bad\u0000id", "n") + (20 until 40).map { BulkStringDoc("id-$it", "n") }

            assertThrows(CommandException::class.java) { store.bulkInsert(documents, BulkInsertMode.OVERWRITE_EXISTING, 100) }

            assertEquals(1, rows("mt_doc_bulkstringdoc"))
            // the one connection is usable, and no temporary table was left on it
            store.bulkInsert(documents.filter { !it.id.contains('\u0000') }, BulkInsertMode.OVERWRITE_EXISTING, 100)
            assertEquals(41, rows("mt_doc_bulkstringdoc"))
        } finally {
            this.source = null
            source.close()
        }
    }

    @Test
    fun the_whole_call_runs_on_one_connection_and_leaves_no_temporary_table_on_it() {
        val source = SingleConnectionDataSource(TestDataSource())
        try {
            this.source = source
            storeOptions { it.registerDocumentType(BulkGuidDoc::class.java).registerDocumentType(BulkIssue::class.java) }
            store.bulkInsert(listOf(BulkGuidDoc(name = "warm"), BulkIssue(title = "up")))
            val before = source.checkouts()

            for (mode in listOf(BulkInsertMode.IGNORE_DUPLICATES, BulkInsertMode.OVERWRITE_EXISTING, BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES, BulkInsertMode.IGNORE_DUPLICATES)) {
                store.bulkInsert(List(10) { BulkGuidDoc(name = "g") } + List(10) { BulkIssue(title = "i") }, mode, 3)
            }

            // one connection for each call, and the same physical one each time: a temporary table left behind would fail the next call
            assertEquals(before + 4, source.checkouts())
            assertEquals(41, rows("mt_doc_bulkguiddoc"))
            assertEquals(41, rows("mt_doc_bulkissue"))
            assertFalse(source.isCheckedOut)
        } finally {
            this.source = null
            source.close()
        }
    }

    @Test
    fun a_pooled_connection_serves_a_bulk_insert_and_goes_back_to_the_pool() {
        val pool = Db.dataSource(maxPool = 1, extra = TestDataSource.WITH_SESSION_TIMEOUT)
        try {
            source = pool
            storeOptions { it.registerDocumentType(BulkGuidDoc::class.java) }

            val first = List(20) { BulkGuidDoc(name = "pooled") }
            store.bulkInsert(first, BulkInsertMode.OVERWRITE_EXISTING, 6)
            store.bulkInsert(List(20) { BulkGuidDoc(name = "pooled") }, BulkInsertMode.IGNORE_DUPLICATES, 6)
            // a call that fails gives its connection back too
            assertThrows(DocumentAlreadyExistsException::class.java) { store.bulkInsert(listOf(BulkGuidDoc(first[0].id, "again"))) }
            store.bulkInsert(List(20) { BulkGuidDoc(name = "pooled") })

            assertEquals(60, rows("mt_doc_bulkguiddoc"))
            assertEquals(0, pool.hikariPoolMXBean.activeConnections)
        } finally {
            source = null
            pool.close()
        }
    }

    @Test
    fun the_statements_of_each_mode_are_reported_before_they_are_sent_and_hold_no_value() {
        storeOptions { it.registerDocumentType(BulkGuidDoc::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()
        val name = SqlText().appendIdentifier(table("mt_doc_bulkguiddoc")).toString()
        val documents = List(5) { BulkGuidDoc(UUID.randomUUID(), "secret value $it") }
        val columns = "id, data, \"mt_dotnet_type\", \"mt_version\""

        sql.clear()
        store.bulkInsert(documents, BulkInsertMode.INSERTS_ONLY, 2)
        assertEquals(List(3) { "COPY $name ($columns) FROM STDIN BINARY" }, sql.statements())

        val create = "create temporary table mt_doc_bulkguiddoc_temp on commit drop as select * from $name limit 0; " + // sql-gate: the expected text of a statement, compared and never run
            "alter table mt_doc_bulkguiddoc_temp add column \"mt_expected_version\" uuid"
        val copy = "COPY mt_doc_bulkguiddoc_temp ($columns, \"mt_expected_version\") FROM STDIN BINARY"
        val copyNew = "insert into $name ($columns) (select $columns from mt_doc_bulkguiddoc_temp) on conflict (id) do nothing" // sql-gate: the expected text of a statement, compared and never run
        val drop = "; drop table mt_doc_bulkguiddoc_temp"

        sql.clear()
        store.bulkInsert(documents, BulkInsertMode.IGNORE_DUPLICATES)
        assertEquals(listOf(create, copy, copyNew + drop), sql.statements())

        sql.clear()
        store.bulkInsert(documents, BulkInsertMode.OVERWRITE_EXISTING)
        assertEquals(listOf(create, copy,
            "insert into $name ($columns) (select $columns from mt_doc_bulkguiddoc_temp) on conflict (id) do update set data = excluded.data, " + // sql-gate: the expected text of a statement, compared and never run
                "\"mt_dotnet_type\" = excluded.\"mt_dotnet_type\", \"mt_version\" = excluded.\"mt_version\", \"mt_last_modified\" = transaction_timestamp()" + drop),
            sql.statements())

        sql.clear()
        store.bulkInsert(documents, BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)
        assertEquals(listOf(create, copy,
            "update $name as target set data = source.data, \"mt_dotnet_type\" = source.\"mt_dotnet_type\", \"mt_version\" = source.\"mt_version\", " +
                "\"mt_last_modified\" = transaction_timestamp() from mt_doc_bulkguiddoc_temp as source where source.id = target.id " +
                "and target.mt_version = source.mt_expected_version; " + copyNew + drop),
            sql.statements())

        assertFalse(sql.executedSql().contains("secret value"))
        assertFalse(sql.executedSql().contains(documents[0].id.toString()))
    }

    @Test
    fun the_temporary_table_of_a_long_table_name_keeps_a_name_of_its_own() {
        assertEquals("mt_doc_x_temp", DocumentBulkLoader.tempTableName("mt_doc_x").value)
        val long = "mt_doc_" + "a".repeat(56)
        val temp = DocumentBulkLoader.tempTableName(long).value
        assertEquals(63, temp.length)
        assertTrue(temp.endsWith("_temp"))
        assertNotEquals(long, temp)
        // cut on a character, never inside one
        assertTrue(DocumentBulkLoader.tempTableName("mt_doc_" + "é".repeat(28)).value.endsWith("é_temp"))
    }

    // ================================================================ the JVM's own: what a bulk insert leaves alone

    @Test
    fun no_listener_is_called_and_the_observer_is_told_of_the_statements_and_nothing_else() {
        val observer = OtherCallbacks()
        val listened = AtomicInteger()
        val listener = object : DocumentSessionListener {
            override fun beforeSaveChanges(session: DocumentSession) { listened.incrementAndGet() }
            override fun documentAddedForStorage(id: Any, document: Any) { listened.incrementAndGet() }
            override fun documentLoaded(id: Any, document: Any) { listened.incrementAndGet() }
        }
        storeOptions { it.registerDocumentType(BulkGuidDoc::class.java).observer(observer).listener(listener) }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.lightweightSession().use { it.store(BulkGuidDoc(name = "warm up")); it.saveChanges() }
        val callsBefore = observer.calls.get()
        val listenedBefore = listened.get()
        synchronized(observer.statements) { observer.statements.clear() }

        store.bulkInsert(List(10) { BulkGuidDoc(name = "quiet") }, BulkInsertMode.OVERWRITE_EXISTING, 4)
        val twice = BulkGuidDoc(UUID.randomUUID(), "twice")
        store.bulkInsert(listOf(twice))
        assertThrows(DocumentAlreadyExistsException::class.java) { store.bulkInsert(listOf(twice)) }

        assertEquals(callsBefore, observer.calls.get())
        assertEquals(listenedBefore, listened.get())
        // create, three copies and the move; then two calls of one copy each
        assertEquals(7, observer.statements.size)
    }

    @Test
    fun an_empty_collection_opens_no_connection_and_a_null_among_the_documents_is_skipped() {
        storeOptions { it.registerDocumentType(BulkGuidDoc::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()
        val counting = TestDataSource()
        val second = StoreOptions.builder(counting).databaseSchemaName(schemaName).registerDocumentType(BulkGuidDoc::class.java).buildStore()

        val before = counting.opened.get()

        second.bulkInsert(emptyList<Any>())
        second.bulkInsert("tenant", listOf<Any?>(null, null), BulkInsertMode.OVERWRITE_EXISTING)
        assertEquals(before, counting.opened.get())

        second.bulkInsert(listOf(BulkGuidDoc(name = "one"), null, BulkGuidDoc(name = "two")))
        assertEquals(2, rows("mt_doc_bulkguiddoc"))
        second.close()
    }

    @Test
    fun a_batch_size_below_one_is_refused_before_anything_is_read() {
        val doc = BulkGuidDoc(name = "untouched")

        assertThrows(IllegalArgumentException::class.java) { store.bulkInsert(listOf(doc), BulkInsertMode.INSERTS_ONLY, 0) }
        assertThrows(IllegalArgumentException::class.java) { store.bulkInsert("t", listOf(doc), BulkInsertMode.OVERWRITE_EXISTING, -5) }

        assertEquals(NIL, doc.id)
    }

    @Test
    fun the_same_id_twice_in_one_call_by_mode() {
        val id = UUID.randomUUID()
        fun twice() = listOf(BulkGuidDoc(id, "first"), BulkGuidDoc(id, "second"))

        assertThrows(DocumentAlreadyExistsException::class.java) { store.bulkInsert(twice()) }
        assertEquals(0, rows("mt_doc_bulkguiddoc"))

        // ignore duplicates keeps the first of the two
        store.bulkInsert(twice(), BulkInsertMode.IGNORE_DUPLICATES)
        assertEquals("first", store.querySession().use { it.load<BulkGuidDoc>(id)!!.name })

        // PostgreSQL refuses an upsert that would write one row twice (21000), and the call leaves nothing
        val failure = assertThrows(CommandException::class.java) { store.bulkInsert(twice().map { BulkGuidDoc(it.id, it.name + " again") }, BulkInsertMode.OVERWRITE_EXISTING) }
        assertEquals("21000", (failure.cause as SQLException).sqlState)
        assertEquals("first", store.querySession().use { it.load<BulkGuidDoc>(id)!!.name })
    }

    /**
     * The command timeout is the driver's timer on a statement, and a `COPY` through pgJDBC's `CopyManager` is not a
     * statement: a copy that waits for a lock waits past the timeout, until the lock is released. Pinned so that
     * nobody assumes otherwise (`docs/marten/BULK_INSERT.md`, "Time limits").
     */
    @Test
    fun the_command_timeout_does_not_bound_a_copy() {
        storeOptions { it.registerDocumentType(BulkGuidDoc::class.java).commandTimeout(Duration.ofMillis(500)) }
        store.bulkInsert(listOf(BulkGuidDoc(name = "warm up")))

        val waiting: CompletableFuture<Void>
        TestDataSource().connection.use { locker ->
            locker.autoCommit = false
            locker.createStatement().use { it.execute(SqlText().append("lock table ").appendIdentifier(table("mt_doc_bulkguiddoc")).append(" in access exclusive mode").toString()) } // sql-gate: text written by SqlText from an identifier and literals
            waiting = CompletableFuture.runAsync { store.bulkInsert(listOf(BulkGuidDoc(name = "behind the lock"))) }
            Thread.sleep(2_000)
            assertFalse(waiting.isDone, "four times the command timeout have passed and the copy still waits")
            locker.rollback()
        }
        waiting.get(10, TimeUnit.SECONDS)
        assertEquals(2, rows("mt_doc_bulkguiddoc"))
    }
}
