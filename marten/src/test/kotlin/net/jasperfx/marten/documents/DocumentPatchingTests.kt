package net.jasperfx.marten.documents

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.documents.PatchExpression
import net.jasperfx.documents.RemoveAction
import net.jasperfx.marten.Casing
import net.jasperfx.marten.CausationIdMetadata
import net.jasperfx.marten.CorrelationIdMetadata
import net.jasperfx.marten.CreatedAtMetadata
import net.jasperfx.marten.DatabaseSchemaName
import net.jasperfx.marten.DocumentIdTypeMismatchException
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.HeadersMetadata
import net.jasperfx.marten.LastModifiedByMetadata
import net.jasperfx.marten.SoftDeletedMetadata
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.Version
import net.jasperfx.marten.delete
import net.jasperfx.marten.load
import net.jasperfx.marten.patch
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

private val NO_ID = UUID(0L, 0L)

internal enum class PatchStatus { OPEN, SHIPPED }

internal class PatchLine(var sku: String = "", var quantity: Int = 0)

/** A line with a member of its own, for a value whose class is not the element type's. */
internal class PatchGiftLine(sku: String = "", quantity: Int = 0, var note: String = "") : PatchLineBase(sku, quantity)

internal open class PatchLineBase(var sku: String = "", var quantity: Int = 0)

internal class PatchAddress(var city: String = "", var zip: String? = null)

/** The document most tests patch: every kind of member a path can end at. */
internal class PatchedOrder(
    var id: UUID = NO_ID,
    var customer: String = "",
    var total: Int = 0,
    var weight: Double = 0.0,
    var status: PatchStatus = PatchStatus.OPEN,
    var address: PatchAddress? = null,
    var tags: MutableList<String> = ArrayList(),
    var lines: MutableList<PatchLine> = ArrayList(),
    var baseLines: MutableList<PatchLineBase> = ArrayList(),
    var optionalNumbers: IntArray? = null,
    var optionalLines: Array<PatchLine>? = null,
    var counts: MutableMap<String, Int> = HashMap(),
    var addresses: MutableMap<String, PatchAddress> = HashMap(),
    /** Declared as anything: nothing says what it holds. */
    var extra: Any? = null,
    /** Stored under a name of its own. */
    @JsonProperty("legacy_code") var code: String? = null,
)

/** Every tracking column on, with a member each, so a load says what the row holds. */
internal class PatchedAudited(
    var id: UUID = NO_ID,
    var label: String = "",
    @CorrelationIdMetadata var correlationId: String? = null,
    @CausationIdMetadata var causationId: String? = null,
    @LastModifiedByMetadata var lastModifiedBy: String? = null,
    @HeadersMetadata var headers: Map<String, Any?>? = null,
    @CreatedAtMetadata var createdAt: OffsetDateTime? = null,
)

internal class PatchedRevisioned(var id: UUID = NO_ID, var label: String = "", @Version var revision: Int = 0)

internal class PatchedVersioned(var id: UUID = NO_ID, var label: String = "", @Version var version: UUID = NO_ID)

internal class PatchedTenanted(var id: UUID = NO_ID, var label: String = "")

internal class PatchedArchived(var id: UUID = NO_ID, var label: String = "", @SoftDeletedMetadata var deleted: Boolean = false)

internal open class PatchedAnimal(var id: UUID = NO_ID, var name: String = "")
internal class PatchedDog(id: UUID = NO_ID, name: String = "", var tricks: Int = 0) : PatchedAnimal(id, name)
internal class PatchedCat(id: UUID = NO_ID, name: String = "", var lives: Int = 9) : PatchedAnimal(id, name)

internal class PatchedByString(var id: String = "", var count: Int = 0)
internal class PatchedByInt(var id: Int = 0, var count: Int = 0)
internal class PatchedByLong(var id: Long = 0, var count: Int = 0)
internal class PatchedByDay(var id: LocalDate? = null, var count: Int = 0)

internal data class PatchCode(val value: UUID)
internal class PatchedByWrapper(var id: PatchCode = PatchCode(NO_ID), var count: Int = 0)

@JvmInline internal value class PatchRef(val value: UUID)
internal class PatchedByValueClass(var id: PatchRef = PatchRef(NO_ID), var count: Int = 0)

/** A table in a schema of its own: the patch function is still the store's. */
@DatabaseSchemaName(DocumentPatchingFixture.OTHER_SCHEMA)
internal class PatchedElsewhere(var id: UUID = NO_ID, var count: Int = 0)

class DocumentPatchingFixture : StoreFixture("documents_patching") {
    override fun configure(options: StoreOptions.Builder) {
        TestSchemas.drop(TestDataSource(), OTHER_SCHEMA)
        options.registerDocumentType(PatchedOrder::class.java)
            .registerDocumentType(PatchedAudited::class.java)
            .registerDocumentType(PatchedRevisioned::class.java)
            .registerDocumentType(PatchedVersioned::class.java)
            .document(PatchedTenanted::class.java) { it.multiTenanted() }
            .document(PatchedArchived::class.java) { it.softDeleted() }
            .document(PatchedAnimal::class.java) { it.addSubClass(PatchedDog::class.java).addSubClass(PatchedCat::class.java) }
            .registerDocumentType(PatchedByString::class.java)
            .registerDocumentType(PatchedByInt::class.java)
            .registerDocumentType(PatchedByLong::class.java)
            .registerDocumentType(PatchedByDay::class.java)
            .registerDocumentType(PatchedByWrapper::class.java)
            .registerDocumentType(PatchedByValueClass::class.java)
            .registerDocumentType(PatchedElsewhere::class.java)
    }

    companion object {
        const val OTHER_SCHEMA: String = "documents_patching_other"
    }
}

/**
 * Patching a stored document by id (#39), the JVM's own tests beside `PatchingCompliance`: what a patch does to the
 * row beside its JSON, which rows it reaches, where it stands in the unit of work, what the session's identity map
 * shows afterwards, the ids it takes and the paths it refuses.
 *
 * Marten's `PatchingTests` are named where a test is one of theirs.
 */
class DocumentPatchingTests : StoreContext<DocumentPatchingFixture>(DocumentPatchingFixture::class.java) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllDocuments()
    }

    private fun save(vararg documents: Any) {
        store.lightweightSession().use { session ->
            session.store(*documents)
            session.saveChanges()
        }
    }

    private fun <T : Any> patch(type: Class<T>, id: Any, configure: (PatchExpression<T>) -> Unit) {
        store.lightweightSession().use { session ->
            configure(session.patch(type, id))
            session.saveChanges()
        }
    }

    private fun order(id: UUID): PatchedOrder = store.querySession().use { it.load(PatchedOrder::class.java, id)!! }

    private fun anOrder(configure: (PatchedOrder) -> Unit = {}): PatchedOrder {
        val order = PatchedOrder(id = UUID.randomUUID(), customer = "Ada", total = 5)
        configure(order)
        save(order)
        return order
    }

    /** The row's [column] as text, read on a connection of the test's own. */
    private fun cell(type: Class<*>, column: String, id: UUID): String? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select ").appendIdentifier(Identifier.of(column)).append("::text from ")
            .appendIdentifier(store.mappingFor(type).tableName).append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from the mapping's table name and a quoted column name
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun refused(action: (PatchExpression<PatchedOrder>) -> Unit): String {
        store.lightweightSession().use { session ->
            val patch = session.patch(PatchedOrder::class.java, UUID.randomUUID())
            return assertThrows(IllegalArgumentException::class.java) { action(patch) }.message!!
        }
    }

    // ---------------------------------------------------------------- the statement

    @Test
    fun a_patch_is_one_statement_through_the_stores_patch_function_in_one_round_trip() {
        val order = anOrder()
        sql.clear()

        store.lightweightSession().use { session ->
            session.patch<PatchedOrder>(order.id).set("total", 7).increment("total").append("tags", "rush")
            session.store(PatchedOrder(id = UUID.randomUUID(), customer = "Grace"))
            session.saveChanges()
        }

        assertEquals(1, sql.statements().size, "the patch and the store beside it are one composite: one round trip")
        val patches = sql.statements().filter { it.contains("mt_jsonb_patch") }
        assertEquals(1, patches.size)
        assertTrue(patches[0].contains("set data = documents_patching.mt_jsonb_patch(d.data, "), patches[0])
        assertEquals(1, Regex("mt_jsonb_patch").findAll(patches[0]).count(), "one call for the three actions")
        val loaded = order(order.id)
        assertEquals(8, loaded.total)
        assertEquals(listOf("rush"), loaded.tags)
    }

    @Test
    fun the_patch_function_is_the_stores_own_for_a_table_in_another_schema() {
        val document = PatchedElsewhere(id = UUID.randomUUID(), count = 1)
        save(document)
        sql.clear()

        patch(PatchedElsewhere::class.java, document.id) { it.increment("count", 4) }

        assertTrue(sql.executedSql().contains("update documents_patching_other.mt_doc_patchedelsewhere as d set data = documents_patching.mt_jsonb_patch("),
            sql.executedSql())
        assertEquals(5, store.querySession().use { it.load<PatchedElsewhere>(document.id)!!.count })
    }

    @Test
    fun an_empty_patch_sends_nothing() {
        val order = anOrder()

        store.lightweightSession().use { session ->
            session.patch<PatchedOrder>(order.id)
            sql.clear()
            val roundTrips = WireCounter.forThisThread().use { wire ->
                session.saveChanges()
                wire.roundTrips()
            }
            assertEquals(0, roundTrips)
            assertTrue(sql.statements().isEmpty())
            assertFalse(session.pendingChanges.hasOutstandingWork())
        }
    }

    @Test
    fun patching_an_id_that_is_not_stored_is_not_an_error() {
        patch(PatchedOrder::class.java, UUID.randomUUID()) { it.set("total", 1) }
    }

    // ---------------------------------------------------------------- the unit of work

    // JasperFx PatchingCompliance.a_patch_commits_with_the_rest_of_the_unit_of_work, which reads its result through a
    // query; here the two documents are read by id
    @Test
    fun a_patch_commits_with_the_rest_of_the_unit_of_work() {
        val order = anOrder { it.total = 3 }
        val other = PatchedOrder(id = UUID.randomUUID(), customer = "Grace")

        store.lightweightSession().use { session ->
            session.patch<PatchedOrder>(order.id).increment("total", 1)
            session.store(other)
            session.saveChanges()
        }

        assertEquals(4, order(order.id).total)
        assertEquals("Grace", order(other.id).customer)
    }

    @Test
    fun a_patch_is_applied_at_the_place_of_its_patch_call_among_the_sessions_work() {
        val id = UUID.randomUUID()

        store.lightweightSession().use { session ->
            session.store(PatchedOrder(id = id, total = 1))
            // queued here, between the two stores, though its action is added after the second one
            val patch = session.patch<PatchedOrder>(id)
            session.store(PatchedOrder(id = id, total = 100))
            patch.set("total", 50)
            session.saveChanges()
        }

        assertEquals(100, order(id).total, "the second store runs after the patch and replaces the document")
    }

    @Test
    fun a_failed_save_changes_nothing_and_the_patch_is_applied_by_the_next_save() {
        val order = anOrder { it.total = 1 }

        store.lightweightSession().use { session ->
            session.patch<PatchedOrder>(order.id).increment("total", 10)
            session.queueSqlCommand("select 1 / 0")
            assertThrows(Exception::class.java) { session.saveChanges() }
            assertEquals(1, order(order.id).total, "the patch rolled back with the statement that failed")

            session.ejectAllPendingChanges()
            session.patch<PatchedOrder>(order.id).increment("total", 10)
            session.saveChanges()
        }

        assertEquals(11, order(order.id).total)
    }

    @Test
    fun ejecting_all_pending_changes_drops_a_patch() {
        val order = anOrder { it.total = 1 }

        store.lightweightSession().use { session ->
            session.patch<PatchedOrder>(order.id).set("total", 2)
            session.ejectAllPendingChanges()
            session.saveChanges()
        }

        assertEquals(1, order(order.id).total)
    }

    /**
     * As in Marten, whose `EjectAllOfType` removes document operations only: a patch is an operation of the unit of
     * work that writes no document instance, so it is listed among the pending operations and not among a type's.
     */
    @Test
    fun a_patch_is_a_pending_operation_that_ejecting_its_type_leaves() {
        val order = anOrder { it.total = 1 }

        store.lightweightSession().use { session ->
            session.patch<PatchedOrder>(order.id).set("total", 2)
            session.store(PatchedOrder(id = UUID.randomUUID(), customer = "ejected"))

            assertTrue(session.pendingChanges.hasOutstandingWork())
            assertEquals(2, session.pendingChanges.operations().size)
            assertEquals(1, session.pendingChanges.operationsFor(PatchedOrder::class.java).size, "the store, not the patch")

            session.ejectAllOfType(PatchedOrder::class.java)
            assertEquals(1, session.pendingChanges.operations().size, "the patch is left")
            session.saveChanges()
        }

        assertEquals(2, order(order.id).total)
    }

    // ---------------------------------------------------------------- the columns beside the JSON

    @Test
    fun a_patch_writes_a_new_guid_version_and_the_time_on_a_type_with_no_guard() {
        val order = anOrder()
        val versionBefore = cell(PatchedOrder::class.java, "mt_version", order.id)
        val modifiedBefore = cell(PatchedOrder::class.java, "mt_last_modified", order.id)
        val classBefore = cell(PatchedOrder::class.java, "mt_dotnet_type", order.id)

        patch(PatchedOrder::class.java, order.id) { it.set("customer", "Grace") }

        assertNotEquals(versionBefore, cell(PatchedOrder::class.java, "mt_version", order.id))
        assertNotEquals(modifiedBefore, cell(PatchedOrder::class.java, "mt_last_modified", order.id))
        assertEquals(classBefore, cell(PatchedOrder::class.java, "mt_dotnet_type", order.id), "a patch does not say what class was stored")
    }

    // Marten Bug_3261_patch_plus_revisions.can_use_patch_with_revision, by id
    @Test
    fun a_patch_writes_the_next_numeric_revision() {
        val document = PatchedRevisioned(id = UUID.randomUUID(), label = "one")
        save(document)
        assertEquals(1, store.querySession().use { it.load<PatchedRevisioned>(document.id)!!.revision })

        patch(PatchedRevisioned::class.java, document.id) { it.set("label", "two") }
        patch(PatchedRevisioned::class.java, document.id) { it.set("label", "three") }

        val loaded = store.querySession().use { it.load<PatchedRevisioned>(document.id)!! }
        assertEquals("three", loaded.label)
        assertEquals(3, loaded.revision)
    }

    // Marten patching_with_altered_metadata_columns: the session's tracking values reach the columns a patch moves
    @Test
    fun a_patch_writes_the_sessions_tracking_values_and_leaves_the_headers_and_the_creation_time() {
        val document = PatchedAudited(id = UUID.randomUUID(), label = "one")
        store.lightweightSession().use { session ->
            session.correlationId = "first-correlation"
            session.causationId = "first-causation"
            session.lastModifiedBy = "ada"
            session.setHeader("source", "import")
            session.store(document)
            session.saveChanges()
        }
        val createdAt = cell(PatchedAudited::class.java, "mt_created_at", document.id)

        store.lightweightSession().use { session ->
            session.correlationId = "second-correlation"
            session.causationId = "second-causation"
            session.lastModifiedBy = "grace"
            session.setHeader("source", "patch")
            session.patch<PatchedAudited>(document.id).set("label", "two")
            session.saveChanges()
        }

        assertEquals("second-correlation", cell(PatchedAudited::class.java, "correlation_id", document.id))
        assertEquals("second-causation", cell(PatchedAudited::class.java, "causation_id", document.id))
        assertEquals("grace", cell(PatchedAudited::class.java, "last_modified_by", document.id))
        assertEquals(createdAt, cell(PatchedAudited::class.java, "mt_created_at", document.id))
        assertTrue(cell(PatchedAudited::class.java, "headers", document.id)!!.contains("import"), "the headers are the write's, not the patch's")

        // the members in the stored JSON are the write's too: a patch changes only what its actions name
        val json = cell(PatchedAudited::class.java, "data", document.id)!!
        assertTrue(json.contains("first-correlation") && json.contains("\"two\""), json)
        // a load gives the members the columns' values
        val loaded = store.querySession().use { it.load<PatchedAudited>(document.id)!! }
        assertEquals("second-correlation", loaded.correlationId)
        assertEquals("grace", loaded.lastModifiedBy)
    }

    @Test
    fun a_patch_checks_no_version() {
        val document = PatchedVersioned(id = UUID.randomUUID(), label = "one")
        save(document)

        // two sessions that both saw the first version: the second patch is not refused
        patch(PatchedVersioned::class.java, document.id) { it.set("label", "two") }
        patch(PatchedVersioned::class.java, document.id) { it.set("label", "three") }

        assertEquals("three", store.querySession().use { it.load<PatchedVersioned>(document.id)!!.label })
    }

    // ---------------------------------------------------------------- the rows a patch reaches

    // Marten PatchingTests.Patching.multi_tenancy: a patch by id stays in the session's tenant
    @Test
    fun a_patch_reaches_only_the_sessions_tenant() {
        val id = UUID.randomUUID()
        store.lightweightSession("green").use { it.store(PatchedTenanted(id = id, label = "green")); it.saveChanges() }
        store.lightweightSession("blue").use { it.store(PatchedTenanted(id = id, label = "blue")); it.saveChanges() }

        store.lightweightSession("green").use { session ->
            session.patch<PatchedTenanted>(id).set("label", "patched")
            session.saveChanges()
        }

        assertEquals("patched", store.querySession("green").use { it.load<PatchedTenanted>(id)!!.label })
        assertEquals("blue", store.querySession("blue").use { it.load<PatchedTenanted>(id)!!.label })
    }

    @Test
    fun a_patch_through_for_tenant_reaches_that_tenant() {
        val id = UUID.randomUUID()
        store.lightweightSession("green").use { it.store(PatchedTenanted(id = id, label = "green")); it.saveChanges() }
        store.lightweightSession("blue").use { it.store(PatchedTenanted(id = id, label = "blue")); it.saveChanges() }

        store.lightweightSession("green").use { session ->
            session.forTenant("blue").patch(PatchedTenanted::class.java, id).set("label", "patched")
            session.saveChanges()
        }

        assertEquals("green", store.querySession("green").use { it.load<PatchedTenanted>(id)!!.label })
        assertEquals("patched", store.querySession("blue").use { it.load<PatchedTenanted>(id)!!.label })
    }

    // JasperFx PatchingCompliance.a_patch_does_not_reach_a_soft_deleted_document, which reads its result through a
    // query; here the row is read by id, which returns a soft-deleted document
    @Test
    fun a_patch_does_not_reach_a_soft_deleted_document() {
        val id = UUID.randomUUID()
        save(PatchedArchived(id = id, label = "here"))
        store.lightweightSession().use { it.delete<PatchedArchived>(id); it.saveChanges() }
        val versionBefore = cell(PatchedArchived::class.java, "mt_version", id)

        patch(PatchedArchived::class.java, id) { it.set("label", "changed") }

        val loaded = store.querySession().use { it.load<PatchedArchived>(id)!! }
        assertEquals("here", loaded.label)
        assertTrue(loaded.deleted)
        assertEquals(versionBefore, cell(PatchedArchived::class.java, "mt_version", id), "nothing of the row moved")
    }

    @Test
    fun a_patch_reaches_a_soft_deleted_document_once_it_is_stored_again() {
        val document = PatchedArchived(id = UUID.randomUUID(), label = "here")
        save(document)
        store.lightweightSession().use { it.delete<PatchedArchived>(document.id); it.saveChanges() }
        save(document)

        patch(PatchedArchived::class.java, document.id) { it.set("label", "changed") }

        assertEquals("changed", store.querySession().use { it.load<PatchedArchived>(document.id)!!.label })
    }

    @Test
    fun a_patch_of_a_sub_class_reaches_only_a_document_of_that_class() {
        val dog = PatchedDog(id = UUID.randomUUID(), name = "Rex", tricks = 1)
        val cat = PatchedCat(id = UUID.randomUUID(), name = "Tom")
        save(dog, cat)

        // the cat's id through the dog's class: no row of that class has it
        patch(PatchedDog::class.java, cat.id) { it.set("name", "renamed") }
        patch(PatchedDog::class.java, dog.id) { it.increment("tricks", 2) }

        assertEquals("Tom", store.querySession().use { it.load<PatchedCat>(cat.id)!!.name })
        assertEquals(3, store.querySession().use { it.load<PatchedDog>(dog.id)!!.tricks })
    }

    @Test
    fun a_patch_of_the_hierarchys_own_type_reaches_every_class_and_knows_only_its_own_members() {
        val dog = PatchedDog(id = UUID.randomUUID(), name = "Rex", tricks = 1)
        save(dog)

        patch(PatchedAnimal::class.java, dog.id) { it.set("name", "Max") }

        assertEquals("Max", store.querySession().use { it.load<PatchedDog>(dog.id)!!.name })
        store.lightweightSession().use { session ->
            val message = assertThrows(IllegalArgumentException::class.java) {
                session.patch<PatchedAnimal>(dog.id).increment("tricks")
            }.message!!
            assertTrue(message.contains("no member 'tricks'"), message)
        }
    }

    // ---------------------------------------------------------------- the identity map

    /**
     * Marten's behaviour, pinned so that changing it is deliberate: a patch touches neither the session's identity
     * map nor the versions it knows. The session keeps the instance it holds, which is now stale.
     */
    @Test
    fun a_session_that_holds_the_document_keeps_its_stale_instance_after_patching_it() {
        val order = anOrder { it.total = 1 }

        store.identitySession().use { session ->
            val held = session.load<PatchedOrder>(order.id)!!
            session.patch<PatchedOrder>(order.id).set("total", 2)
            session.saveChanges()

            assertSame(held, session.load<PatchedOrder>(order.id), "the identity map answers with the instance it holds")
            assertEquals(1, held.total, "which does not have the patch")
            assertEquals(2, order(order.id).total, "though the row does")

            // storing the stale instance writes its state over the patch
            held.customer = "Grace"
            session.store(held)
            session.saveChanges()
        }

        val loaded = order(order.id)
        assertEquals("Grace", loaded.customer)
        assertEquals(1, loaded.total, "the patch is gone")
    }

    @Test
    fun storing_a_held_document_after_patching_it_is_refused_on_an_optimistically_concurrent_type() {
        val document = PatchedVersioned(id = UUID.randomUUID(), label = "one")
        save(document)

        store.identitySession().use { session ->
            val held = session.load<PatchedVersioned>(document.id)!!
            session.patch<PatchedVersioned>(document.id).set("label", "two")
            session.saveChanges()

            // the patch wrote a new version, and the session still expects the one it loaded
            held.label = "three"
            session.store(held)
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        }

        assertEquals("two", store.querySession().use { it.load<PatchedVersioned>(document.id)!!.label })
    }

    // ---------------------------------------------------------------- the ids a patch takes

    @Test
    fun a_patch_takes_every_kind_of_id_a_load_takes() {
        val day = LocalDate.of(2026, 12, 24)
        val code = PatchCode(UUID.randomUUID())
        val ref = PatchRef(UUID.randomUUID())
        save(PatchedByString(id = "a-1", count = 1), PatchedByInt(id = 41, count = 1), PatchedByLong(id = 42L, count = 1),
            PatchedByDay(id = day, count = 1), PatchedByWrapper(id = code, count = 1), PatchedByValueClass(id = ref, count = 1))

        store.lightweightSession().use { session ->
            session.patch<PatchedByString>("a-1").increment("count")
            session.patch<PatchedByInt>(41).increment("count")
            session.patch<PatchedByLong>(42L).increment("count")
            session.patch<PatchedByDay>(day).increment("count")
            session.patch<PatchedByWrapper>(code).increment("count")
            // a value class id, as the value class and as what it wraps
            session.patch<PatchedByValueClass>(ref).increment("count")
            session.patch<PatchedByValueClass>(ref.value).increment("count")
            session.saveChanges()
        }

        store.querySession().use { query ->
            assertEquals(2, query.load<PatchedByString>("a-1")!!.count)
            assertEquals(2, query.load<PatchedByInt>(41)!!.count)
            assertEquals(2, query.load<PatchedByLong>(42L)!!.count)
            assertEquals(2, query.load<PatchedByDay>(day)!!.count)
            assertEquals(2, query.load<PatchedByWrapper>(code)!!.count)
            assertEquals(3, query.load<PatchedByValueClass>(ref)!!.count)
        }
    }

    @Test
    fun an_id_of_another_type_is_refused_when_the_patch_is_asked_for() {
        store.lightweightSession().use { session ->
            assertThrows(DocumentIdTypeMismatchException::class.java) { session.patch<PatchedOrder>("not-a-guid") }
            assertThrows(DocumentIdTypeMismatchException::class.java) { session.patch<PatchedByInt>(UUID.randomUUID()) }
            assertFalse(session.pendingChanges.hasOutstandingWork(), "a refused patch is not queued")
        }
    }

    // ---------------------------------------------------------------- values

    @Test
    fun set_takes_a_null_an_object_a_list_and_a_map() {
        val order = anOrder { it.address = PatchAddress("Oslo", "0150"); it.code = "A" }

        patch(PatchedOrder::class.java, order.id) {
            it.set("address.zip", null)
                .set("code", null)
                .set("tags", listOf("a", "b"))
                .set("counts", mapOf("north" to 2))
                .set("lines", listOf(PatchLine("sku-1", 3)))
        }

        val loaded = order(order.id)
        assertNull(loaded.address!!.zip)
        assertEquals("Oslo", loaded.address!!.city)
        assertNull(loaded.code)
        assertEquals(listOf("a", "b"), loaded.tags)
        assertEquals(mapOf("north" to 2), loaded.counts)
        assertEquals(3, loaded.lines.single().quantity)
    }

    @Test
    fun duplicate_into_a_member_whose_parent_is_null_creates_the_parent() {
        val order = anOrder { it.address = null }

        patch(PatchedOrder::class.java, order.id) { it.duplicate("customer", "address.city") }

        assertEquals("Ada", order(order.id).address!!.city)
    }

    /**
     * Marten's `set` is PostgreSQL's `jsonb_set`, which writes the last part of a path and never the parts before it.
     * `duplicate` and `rename` do create the parents of where they write (`mt_jsonb_fix_null_parent`).
     */
    @Test
    fun set_below_a_parent_that_is_null_or_absent_changes_nothing() {
        val order = anOrder { it.address = null }

        patch(PatchedOrder::class.java, order.id) { it.set("address.city", "Oslo").setByName("zone", "address", 4).set("total", 6) }

        val loaded = order(order.id)
        assertNull(loaded.address)
        assertEquals(6, loaded.total, "the other actions of the patch are applied")
    }

    /**
     * Marten's `mt_jsonb_move` and `mt_jsonb_copy` read the source and write what they read: when the document has
     * no such member the function answers SQL null, the row's `data` would be null, and the statement fails on the
     * column's not-null constraint. The whole unit of work rolls back. Pinned as Marten 10.7.0's behaviour (measured
     * against Marten in the interop harness); the functions are Marten's source, which schema parity keeps.
     */
    @Test
    fun rename_or_duplicate_of_a_member_the_document_does_not_hold_fails_the_save() {
        val order = anOrder()

        for (action in listOf<(PatchExpression<PatchedOrder>) -> Unit>({ it.rename("never_stored", "customer") }, {
            it.deleteByName("customer").duplicate("customer", "code")
        })) {
            store.lightweightSession().use { session ->
                action(session.patch<PatchedOrder>(order.id))
                session.store(PatchedOrder(id = UUID.randomUUID(), customer = "beside"))
                val failure = assertThrows(Exception::class.java) { session.saveChanges() }
                assertTrue(failure.message!!.contains("null value in column \"data\""), failure.message)
            }
        }

        assertEquals("Ada", order(order.id).customer, "nothing of either unit of work was committed")
    }

    @Test
    fun an_enum_value_is_stored_as_the_store_stores_enums() {
        val order = anOrder()

        patch(PatchedOrder::class.java, order.id) { it.set("status", PatchStatus.SHIPPED) }

        assertEquals(PatchStatus.SHIPPED, order(order.id).status)
        assertTrue(cell(PatchedOrder::class.java, "data", order.id)!!.contains("\"status\": 1"), "an integer, the store's default")
    }

    @Test
    fun a_value_is_serialized_as_the_class_it_is() {
        val order = anOrder()

        patch(PatchedOrder::class.java, order.id) { it.append("baseLines", PatchGiftLine("sku-9", 1, "wrapped")) }

        val json = cell(PatchedOrder::class.java, "data", order.id)!!
        assertTrue(json.contains("\"note\": \"wrapped\""), "the sub-class's member is stored: $json")
        assertFalse(json.contains("\$type"), "and nothing says which class it was")
        assertEquals("sku-9", order(order.id).baseLines.single().sku)
    }

    @Test
    fun a_member_declared_as_anything_takes_any_action_and_any_path_below_it() {
        val order = anOrder { it.extra = mapOf("visits" to 1, "notes" to listOf("a")) }

        patch(PatchedOrder::class.java, order.id) {
            it.increment("extra.visits", 2).append("extra.notes", "b").set("extra.flag", true)
        }

        val extra = order(order.id).extra as Map<*, *>
        assertEquals(3, (extra["visits"] as Number).toInt())
        assertEquals(listOf("a", "b"), extra["notes"])
        assertEquals(true, extra["flag"])
    }

    // ---------------------------------------------------------------- maps

    @Test
    fun a_map_entry_is_named_by_its_key_after_the_member() {
        val order = anOrder { it.counts["north"] = 1; it.addresses["home"] = PatchAddress("Oslo") }

        patch(PatchedOrder::class.java, order.id) {
            it.increment("counts.north", 4).set("counts.south", 9).set("addresses.home.city", "Bergen").delete("counts.north")
        }

        val loaded = order(order.id)
        assertEquals(mapOf("south" to 9), loaded.counts)
        assertEquals("Bergen", loaded.addresses["home"]!!.city)
    }

    @Test
    fun remove_on_a_map_takes_the_key_and_the_append_forms_with_a_key_put_an_entry() {
        val order = anOrder { it.counts["north"] = 1 }

        patch(PatchedOrder::class.java, order.id) {
            it.append("counts", "south", 2).appendIfNotExists("counts", "south", 99).append("counts", "north", 5).remove("counts", "south")
        }

        assertEquals(mapOf("north" to 5), order(order.id).counts, "append with a key replaces what the key held; if-not-exists leaves it")
    }

    // ---------------------------------------------------------------- an absent member

    // JasperFx PatchingCompliance.remove_a_value_from_an_absent_member_leaves_the_document_unchanged (jasperfx#1498,
    // marten#6407), added after JasperFx 3.35.0
    @ParameterizedTest
    @EnumSource(RemoveAction::class)
    fun remove_a_value_from_an_absent_member_leaves_the_document_unchanged(action: RemoveAction) {
        val order = withoutOptionalArrays()

        patch(PatchedOrder::class.java, order.id) { it.remove("optionalNumbers", 3, action) }

        shouldBeUnchanged(order)
    }

    // JasperFx PatchingCompliance.remove_an_object_from_an_absent_member_leaves_the_document_unchanged (polecat#1267),
    // added after JasperFx 3.35.0
    @ParameterizedTest
    @EnumSource(RemoveAction::class)
    fun remove_an_object_from_an_absent_member_leaves_the_document_unchanged(action: RemoveAction) {
        val line = PatchLine("sku-1", 1)
        val order = withoutOptionalArrays(line)

        patch(PatchedOrder::class.java, order.id) { it.remove("optionalLines", line, action) }

        shouldBeUnchanged(order)
    }

    /** An order whose two optional arrays were stored and then patched away, so the stored JSON has neither member. */
    private fun withoutOptionalArrays(line: PatchLine = PatchLine("sku-1", 1)): PatchedOrder {
        val order = anOrder { it.total = 42; it.tags = arrayListOf("a"); it.optionalNumbers = intArrayOf(3); it.optionalLines = arrayOf(line) }
        patch(PatchedOrder::class.java, order.id) { it.delete("optionalNumbers").delete("optionalLines") }
        val loaded = order(order.id)
        assertNull(loaded.optionalNumbers)
        assertNull(loaded.optionalLines)
        return order
    }

    private fun shouldBeUnchanged(order: PatchedOrder) {
        val loaded = order(order.id)
        assertEquals(42, loaded.total)
        assertEquals(order.customer, loaded.customer)
        assertEquals(order.tags, loaded.tags)
        assertNull(loaded.optionalNumbers)
        assertNull(loaded.optionalLines)
        val json = cell(PatchedOrder::class.java, "data", order.id)!!
        assertFalse(json.contains("optionalNumbers") || json.contains("optionalLines"), "the members are still absent: $json")
    }

    @Test
    fun increment_of_an_absent_member_starts_from_zero() {
        val order = anOrder()
        patch(PatchedOrder::class.java, order.id) { it.delete("total") }

        patch(PatchedOrder::class.java, order.id) { it.increment("total", 6).increment("counts.fresh") }

        val loaded = order(order.id)
        assertEquals(6, loaded.total)
        assertEquals(1, loaded.counts["fresh"])
    }

    @Test
    fun the_list_and_map_actions_on_a_member_the_document_does_not_hold() {
        val order = anOrder { it.tags = arrayListOf("a"); it.counts["north"] = 1 }
        patch(PatchedOrder::class.java, order.id) { it.delete("tags").delete("counts").delete("optionalNumbers") }
        val absent = cell(PatchedOrder::class.java, "data", order.id)!!
        assertFalse(absent.contains("tags") || absent.contains("counts"), absent)

        // nothing to take out, no map to put an entry in, and nothing to delete: the document stays as it is
        patch(PatchedOrder::class.java, order.id) { it.remove("counts", "north").append("counts", "south", 2).delete("tags") }
        assertEquals(absent, cell(PatchedOrder::class.java, "data", order.id))

        // append and append-if-not-exists make the list
        patch(PatchedOrder::class.java, order.id) { it.append("tags", "first").appendIfNotExists("optionalNumbers", 7) }
        val made = cell(PatchedOrder::class.java, "data", order.id)!!
        assertTrue(made.contains("\"tags\": [\"first\"]") && made.contains("\"optionalNumbers\": [7]"), made)
    }

    // ---------------------------------------------------------------- stored names

    @Test
    fun a_path_names_a_member_as_the_class_declares_it_and_the_by_name_forms_take_the_stored_name() {
        val order = anOrder { it.code = "A"; it.address = PatchAddress("Oslo") }

        patch(PatchedOrder::class.java, order.id) { it.set("code", "B") }
        var json = cell(PatchedOrder::class.java, "data", order.id)!!
        assertTrue(json.contains("\"legacy_code\": \"B\""), json)
        assertFalse(json.contains("\"code\""), "the declared name is not what is stored: $json")

        // the by-name forms are not checked and not renamed: they reach what the class does not declare
        patch(PatchedOrder::class.java, order.id) {
            it.setByName("legacy_code", "C").setByName("retired", 7).setByName("since", "address", 1999)
        }
        json = cell(PatchedOrder::class.java, "data", order.id)!!
        assertTrue(json.contains("\"legacy_code\": \"C\"") && json.contains("\"retired\": 7") && json.contains("\"since\": 1999"), json)
        assertEquals("C", order(order.id).code)

        patch(PatchedOrder::class.java, order.id) { it.deleteByName("retired").deleteByName("since", "address") }
        json = cell(PatchedOrder::class.java, "data", order.id)!!
        assertFalse(json.contains("retired") || json.contains("since"), json)
    }

    @Test
    fun rename_moves_the_value_stored_under_an_old_name_to_a_member() {
        val order = anOrder { it.address = PatchAddress("Bergen") }
        patch(PatchedOrder::class.java, order.id) { it.setByName("buyer", "Grace").setByName("town", "address", "Oslo") }

        patch(PatchedOrder::class.java, order.id) { it.rename("buyer", "customer").rename("town", "address.city") }

        val loaded = order(order.id)
        assertEquals("Grace", loaded.customer)
        assertEquals("Oslo", loaded.address!!.city)
        val json = cell(PatchedOrder::class.java, "data", order.id)!!
        assertFalse(json.contains("buyer") || json.contains("town"), json)
    }

    // ---------------------------------------------------------------- what is refused when the action is added

    @Test
    fun a_path_that_names_no_member_is_refused_with_the_members_the_type_has() {
        val message = refused { it.set("totl", 1) }

        assertTrue(message.contains("'totl'") && message.contains(PatchedOrder::class.java.name), message)
        assertTrue(message.contains("no member 'totl'") && message.contains("total"), message)
        assertTrue(refused { it.set("address.town", "x") }.contains("no member 'town'"))
        assertTrue(refused { it.duplicate("customer", "nowhere") }.contains("no member 'nowhere'"))
        assertTrue(refused { it.rename("old", "nowhere") }.contains("no member 'nowhere'"))
        assertTrue(refused { it.setByName("x", "nowhere", 1) }.contains("no member 'nowhere'"))
        assertTrue(refused { it.deleteByName("x", "nowhere") }.contains("no member 'nowhere'"))
        // the stored name is not a path: the path is the declared name
        assertTrue(refused { it.set("legacy_code", "x") }.contains("no member 'legacy_code'"))
    }

    @Test
    fun a_path_cannot_go_through_a_list_element_or_into_a_value_with_no_members() {
        assertTrue(refused { it.set("lines.sku", "x") }.contains("cannot go through a list element"))
        assertTrue(refused { it.set("tags.0", "x") }.contains("cannot go through a list element"))
        assertTrue(refused { it.set("customer.length", 1) }.contains("no member"))
    }

    @Test
    fun a_map_key_that_holds_a_dot_cannot_be_named() {
        // "north.east" would be the key `north` and then a member `east` of a number
        val message = refused { it.increment("counts.north.east") }

        assertTrue(message.contains("a key that holds a '.' cannot be named in a path"), message)
    }

    @Test
    fun an_empty_path_or_an_empty_part_is_refused() {
        assertTrue(refused { it.set("", 1) }.contains("empty"))
        assertTrue(refused { it.set("address..city", 1) }.contains("empty part"))
        assertTrue(refused { it.set("address.", 1) }.contains("empty part"))
        assertTrue(refused { it.setByName("", 1) }.contains("empty"))
        assertTrue(refused { it.rename("", "customer") }.contains("empty"))
    }

    @Test
    fun increment_takes_a_number_and_a_whole_number_takes_a_whole_increment() {
        assertTrue(refused { it.increment("customer") }.contains("increment takes a number"))
        assertTrue(refused { it.increment("tags") }.contains("increment takes a number"))
        assertTrue(refused { it.increment("total", 2.5) }.contains("whole-number"))
        assertTrue(refused { it.increment("counts.north", 0.5f) }.contains("whole-number"))
    }

    @Test
    fun the_list_actions_take_a_collection_and_the_key_forms_a_map() {
        assertTrue(refused { it.append("customer", "x") }.contains("append takes a collection or an array"))
        assertTrue(refused { it.appendIfNotExists("address", "x") }.contains("appendIfNotExists takes a collection"))
        assertTrue(refused { it.insert("total", 1) }.contains("insert takes a collection"))
        assertTrue(refused { it.insertIfNotExists("counts", 1, 0) }.contains("insertIfNotExists takes a collection"))
        assertTrue(refused { it.remove("customer", "x") }.contains("remove takes a collection"))
        assertTrue(refused { it.remove("counts", "north", RemoveAction.REMOVE_ALL) }.contains("remove takes a collection"))
        assertTrue(refused { it.append("tags", "key", "x") }.contains("with a key takes a map"))
        assertTrue(refused { it.appendIfNotExists("customer", "key", "x") }.contains("with a key takes a map"))
        assertTrue(refused { it.remove("counts", 5) }.contains("takes the key of an entry"))
        assertTrue(refused { it.insert("tags", "x", -1) }.contains("a position starts at zero"))
        assertEquals("At least one destination must be given", refused { it.duplicate("customer") })
    }

    @Test
    fun a_refused_action_adds_nothing_and_the_patch_goes_on() {
        val order = anOrder { it.total = 1 }

        store.lightweightSession().use { session ->
            val patch = session.patch<PatchedOrder>(order.id)
            assertThrows(IllegalArgumentException::class.java) { patch.set("nope", 1) }
            patch.increment("total")
            session.saveChanges()
        }

        assertEquals(2, order(order.id).total)
    }

    @Test
    fun a_query_session_has_no_patch_and_a_closed_session_refuses_one() {
        val session = store.lightweightSession()
        session.close()

        assertThrows(IllegalStateException::class.java) { session.patch<PatchedOrder>(UUID.randomUUID()) }
    }

    @Test
    fun the_array_and_list_actions_on_values() {
        val order = anOrder { it.tags = arrayListOf("a", "b", "a"); it.optionalNumbers = intArrayOf(1, 2) }

        patch(PatchedOrder::class.java, order.id) {
            it.remove("tags", "a")
                .insert("tags", "front", 0)
                .appendIfNotExists("tags", "b")
                .insertIfNotExists("tags", "z")
                .append("optionalNumbers", 3)
                .remove("optionalNumbers", 1, RemoveAction.REMOVE_ALL)
        }

        val loaded = order(order.id)
        assertEquals(listOf("front", "b", "a", "z"), loaded.tags)
        assertArrayEquals(intArrayOf(2, 3), loaded.optionalNumbers)
        assertNotNull(loaded.address ?: PatchAddress())
    }
}

/** A document with members whose stored names depend on the store's casing. */
internal class PatchedShipment(
    var id: UUID = NO_ID,
    var trackingNumber: String = "",
    var packageCount: Int = 0,
    var status: PatchStatus = PatchStatus.OPEN,
    var deliveryAddress: PatchAddress? = null,
    var stopsByRegion: MutableMap<String, Int> = HashMap(),
)

/** The stored names a path resolves to under each casing, and an enum value under each enum storage (#39). */
class DocumentPatchNamingTests : OneOffConfigurationsContext("documents_patching_naming") {
    private fun store(casing: Casing, enums: EnumStorage = EnumStorage.AS_INTEGER): DocumentStore = storeOptions {
        it.serialization { s -> s.casing(casing).enumStorage(enums) }.registerDocumentType(PatchedShipment::class.java)
    }

    private fun json(store: DocumentStore, id: UUID): String = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select data::text from ").appendIdentifier(store.mappingFor(PatchedShipment::class.java).tableName)
            .append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from the mapping's table name
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }
    }

    private fun patched(store: DocumentStore): UUID {
        val id = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.store(PatchedShipment(id = id, trackingNumber = "T-1", packageCount = 1, deliveryAddress = PatchAddress("Oslo")))
            session.patch<PatchedShipment>(id)
                .set("trackingNumber", "T-2")
                .increment("packageCount")
                .set("deliveryAddress.city", "Bergen")
                .set("stopsByRegion.northEast", 2)
                .set("status", PatchStatus.SHIPPED)
                .setByName("addedByName", true)
            session.saveChanges()
        }
        val loaded = store.querySession().use { it.load<PatchedShipment>(id)!! }
        assertEquals("T-2", loaded.trackingNumber)
        assertEquals(2, loaded.packageCount)
        assertEquals("Bergen", loaded.deliveryAddress!!.city)
        assertEquals(mapOf("northEast" to 2), loaded.stopsByRegion)
        assertEquals(PatchStatus.SHIPPED, loaded.status)
        return id
    }

    @Test
    fun under_the_default_casing_a_member_is_stored_as_declared() {
        val store = store(Casing.DEFAULT)

        val json = json(store, patched(store))

        assertTrue(json.contains("\"trackingNumber\": \"T-2\"") && json.contains("\"packageCount\": 2"), json)
        assertTrue(json.contains("\"addedByName\": true"), json)
    }

    @Test
    fun under_snake_case_a_path_of_declared_names_reaches_the_snake_cased_members() {
        val store = store(Casing.SNAKE_CASE, EnumStorage.AS_STRING)

        val json = json(store, patched(store))

        assertTrue(json.contains("\"tracking_number\": \"T-2\"") && json.contains("\"package_count\": 2"), json)
        assertTrue(json.contains("\"delivery_address\": {\"zip\": null, \"city\": \"Bergen\"}") || json.contains("\"city\": \"Bergen\""), json)
        assertFalse(json.contains("trackingNumber") || json.contains("packageCount"), "no member was written under its declared name: $json")
        // a map key is data, not a member name: it is stored as written
        assertTrue(json.contains("\"northEast\": 2"), json)
        assertTrue(json.contains("\"status\": \"SHIPPED\""), "the enum as the store stores it: $json")
        // a by-name form is not re-cased
        assertTrue(json.contains("\"addedByName\": true"), json)
    }
}
