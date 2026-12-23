package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentIdRequiredException
import net.jasperfx.marten.DocumentIdTypeMismatchException
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.MultiTenanted
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.checkExists
import net.jasperfx.marten.delete
import net.jasperfx.marten.load
import net.jasperfx.marten.loadMany
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.TestDataSource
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
import java.time.LocalDate
import java.util.UUID

private val NO_DAY: LocalDate = LocalDate.of(1, 1, 1)
private val NO_UUID = UUID(0L, 0L)

// ---- a day as the id ----
internal class DailyTotal(var id: LocalDate = NO_DAY, var orders: Int = 0)
internal class OptionalDay(var id: LocalDate? = null, var note: String = "")
internal data class BusinessDay(val value: LocalDate)
internal class DayBook(var id: BusinessDay = BusinessDay(NO_DAY), var note: String = "")
@MultiTenanted internal class TenantDay(var id: LocalDate = NO_DAY, var orders: Int = 0)

// ---- a Kotlin value class as the id ----
@JvmInline internal value class InvoiceId(val value: UUID)
@JvmInline internal value class OrderRef(val value: UUID)
@JvmInline internal value class Sku(val value: String)
internal class Invoice(var id: InvoiceId = InvoiceId(NO_UUID), var total: Int = 0)
internal class Product(val id: Sku, var name: String = "")
internal class Draft(var id: InvoiceId? = null, var text: String = "")

/**
 * The id kinds #36 adds, on real tables: a day (`LocalDate` in a `date` column, Marten's `DateOnly` id), raw and
 * wrapped, and what a Kotlin `@JvmInline value class` id does. Marten's own tests of the day id are
 * `DateOnlyIdDocumentCompliance`'s facts, ported under that name; these are the JVM's.
 */
class DocumentIdKindsTests : StoreContext<DocumentIdKindsFixture>(DocumentIdKindsFixture::class.java) {
    private fun query(sql: SqlText, member: String?): List<String?> = TestDataSource().connection.use { conn ->
        conn.prepareStatement(sql.toString()).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            if (member != null) ps.setString(1, member)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    private fun name(table: String) = DbObjectName(Identifier.of(fixture.schemaName), Identifier.of(table))

    /** The id column of every row, as text, in order. */
    private fun ids(table: String): List<String?> = query(SqlText().append("select id::text from ").appendIdentifier(name(table)).append(" order by 1"), null)

    /** One member of every row's `data`, as text, in order. */
    private fun member(table: String, member: String): List<String?> =
        query(SqlText().append("select data ->> ? from ").appendIdentifier(name(table)).append(" order by 1"), member)

    private fun tenants(table: String): List<String?> = query(SqlText().append("select tenant_id from ").appendIdentifier(name(table)).append(" order by 1"), null)

    private fun columnType(table: String, column: String): String = TestDataSource().connection.use { conn ->
        conn.prepareStatement("select data_type from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?").use { ps ->
            ps.setString(1, fixture.schemaName); ps.setString(2, table); ps.setString(3, column)
            ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }
    }

    private fun saved(vararg documents: Any, tenant: String? = null) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use { it.store(*documents); it.saveChanges() }
    }

    override fun beforeTest() {
        store.advanced.clean.deleteAllDocuments()
    }

    // ---------------------------------------------------------------- a day

    @Test
    fun a_day_id_is_a_date_column_and_the_document_carries_the_iso_day() {
        val day = LocalDate.of(2026, 12, 23)
        saved(DailyTotal(day, 4))

        assertEquals("date", columnType("mt_doc_dailytotal", "id"))
        assertEquals(listOf("2026-12-23"), ids("mt_doc_dailytotal"))
        assertEquals(listOf("2026-12-23"), member("mt_doc_dailytotal", "id"), "System.Text.Json's DateOnly form")
    }

    @Test
    fun a_day_id_goes_through_every_session_call() {
        val first = LocalDate.of(2026, 1, 31)
        val second = LocalDate.of(2026, 2, 1)
        store.lightweightSession().use { session ->
            session.insert(DailyTotal(first, 1), DailyTotal(second, 2))
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            assertEquals(1, session.load<DailyTotal>(first)!!.orders)
            assertEquals(listOf(1, 2), session.loadMany<DailyTotal>(listOf(second, first, LocalDate.of(2030, 1, 1))).map { it.orders }.sorted())
            assertTrue(session.checkExists<DailyTotal>(second))
            assertFalse(session.checkExists<DailyTotal>(LocalDate.of(2030, 1, 1)))

            session.update(DailyTotal(first, 10))
            session.delete<DailyTotal>(second)
            session.saveChanges()
        }

        assertEquals(listOf("2026-01-31"), ids("mt_doc_dailytotal"))
        assertEquals(listOf("10"), member("mt_doc_dailytotal", "orders"))

        val again = assertThrows(DocumentAlreadyExistsException::class.java) {
            store.lightweightSession().use { it.insert(DailyTotal(first, 0)); it.saveChanges() }
        }
        assertEquals(first, again.id)
    }

    @Test
    fun the_days_of_dotnets_range_round_trip_and_a_day_outside_it_is_refused() {
        // 1582-10-10 does not exist in a Julian-to-Gregorian calendar; both sides count days proleptically
        val days = listOf(LocalDate.of(1, 1, 2), LocalDate.of(1582, 10, 10), LocalDate.of(9999, 12, 31))
        saved(*days.map { DailyTotal(it, it.year) }.toTypedArray())

        store.querySession().use { session ->
            for (day in days) assertEquals(day, session.load<DailyTotal>(day)!!.id)
            assertEquals(days, session.loadMany<DailyTotal>(days).map { it.id }.sorted())
        }

        // PostgreSQL's date goes further both ways; .NET's DateOnly does not, so the store does not either
        for (outside in listOf(LocalDate.of(10000, 1, 1), LocalDate.of(0, 12, 31))) {
            val refused = assertThrows(IllegalArgumentException::class.java) {
                store.lightweightSession().use { it.store(DailyTotal(outside, 1)); it.saveChanges() }
            }
            assertTrue(refused.message!!.contains("the years 1 to 9999"), refused.message)
        }
        assertEquals(3, ids("mt_doc_dailytotal").size)
    }

    @Test
    fun a_day_is_never_generated_so_an_empty_one_is_refused_at_the_call() {
        store.lightweightSession().use { session ->
            val unset = assertThrows(DocumentIdRequiredException::class.java) { session.store(DailyTotal(orders = 1)) }
            assertTrue(unset.message!!.contains("0001-01-01") || unset.message!!.contains("day"), unset.message)
            assertThrows(DocumentIdRequiredException::class.java) { session.insert(OptionalDay()) }
            assertThrows(DocumentIdRequiredException::class.java) { session.store(DayBook()) }
            assertThrows(DocumentIdRequiredException::class.java) { session.update(DailyTotal()) }
            assertFalse(session.pendingChanges.hasOutstandingWork())
        }
    }

    @Test
    fun a_wrapped_day_is_stored_as_its_day_and_loaded_by_the_wrapper() {
        val day = BusinessDay(LocalDate.of(2026, 12, 24))
        saved(DayBook(day, "closed"), DayBook(BusinessDay(LocalDate.of(2026, 12, 25)), "holiday"))

        assertEquals("date", columnType("mt_doc_daybook", "id"))
        assertEquals(listOf("2026-12-24", "2026-12-25"), ids("mt_doc_daybook"))
        store.lightweightSession().use { session ->
            assertEquals("closed", session.load<DayBook>(day)!!.note)
            assertEquals(2, session.loadMany<DayBook>(listOf(day, BusinessDay(LocalDate.of(2026, 12, 25)))).size)
            assertThrows(DocumentIdTypeMismatchException::class.java) { session.load<DayBook>(day.value) }
            session.delete<DayBook>(day)
            session.saveChanges()
        }
        assertEquals(listOf("2026-12-25"), ids("mt_doc_daybook"))
    }

    @Test
    fun the_same_day_is_a_document_per_tenant_under_the_tenancy_annotation() {
        val day = LocalDate.of(2026, 6, 30)
        saved(TenantDay(day, 1), tenant = "red")
        saved(TenantDay(day, 2), tenant = "blue")

        assertEquals(listOf("blue", "red"), tenants("mt_doc_tenantday"))
        store.querySession("red").use { assertEquals(1, it.load<TenantDay>(day)!!.orders) }
        store.querySession("blue").use { assertEquals(2, it.load<TenantDay>(day)!!.orders) }
        store.querySession("green").use { assertNull(it.load<TenantDay>(day)) }
    }

    // ---------------------------------------------------------------- a Kotlin value class

    @Test
    fun a_value_class_id_is_mapped_as_the_type_it_wraps() {
        val mapping = store.mappingFor(Invoice::class.java)

        assertEquals(UUID::class.java, mapping.idType, "the compiler erased InvoiceId: the member holds a UUID")
        assertEquals("id", mapping.idMember)
        assertEquals(String::class.java, store.mappingFor(Product::class.java).idType)
    }

    @Test
    fun a_value_class_id_is_assigned_through_its_mangled_setter_and_written_as_the_bare_value() {
        val invoice = Invoice(total = 12)
        store.lightweightSession().use { session ->
            session.store(invoice)
            assertNotEquals(NO_UUID, invoice.id.value, "assigned at the call")
            session.saveChanges()
        }

        assertEquals("uuid", columnType("mt_doc_invoice", "id"))
        assertEquals(listOf(invoice.id.value.toString()), ids("mt_doc_invoice"))
        assertEquals(listOf(invoice.id.value.toString()), member("mt_doc_invoice", "id"), "the JSON holds the value, under the property's own name")
        assertEquals(listOf("12"), member("mt_doc_invoice", "total"))
    }

    @Test
    fun a_value_class_id_is_given_to_a_session_as_the_value_class_or_as_what_it_wraps() {
        val invoice = Invoice(InvoiceId(UUID.randomUUID()), 7)
        val product = Product(Sku("sku-" + UUID.randomUUID()), "lamp")
        saved(invoice, product)

        store.identitySession().use { session ->
            val byValueClass = session.load<Invoice>(invoice.id)!!
            assertEquals(invoice.id, byValueClass.id)
            assertEquals(7, byValueClass.total)
            assertSame(byValueClass, session.load<Invoice>(invoice.id.value), "one identity-map key: the underlying UUID")
            assertEquals(1, session.loadMany<Invoice>(listOf(invoice.id, InvoiceId(UUID.randomUUID()))).size)
            assertTrue(session.checkExists<Invoice>(invoice.id))
            assertEquals("lamp", session.load<Product>(product.id)!!.name)
            assertEquals("lamp", session.load<Product>(product.id.value)!!.name)

            session.delete<Invoice>(invoice.id)
            session.delete(product)
            session.saveChanges()
        }

        assertEquals(emptyList<String?>(), ids("mt_doc_invoice"))
        assertEquals(emptyList<String?>(), ids("mt_doc_product"))
    }

    @Test
    fun another_value_class_around_the_same_type_is_not_told_apart() {
        // After erasure the mapping knows a UUID member and nothing of InvoiceId, so any value class around a UUID
        // unwraps to a usable id. A wrapping class or record (BusinessDay above) is told apart; a value class is not.
        val invoice = Invoice(InvoiceId(UUID.randomUUID()), 3)
        saved(invoice)

        store.querySession().use { session ->
            assertEquals(3, session.load<Invoice>(OrderRef(invoice.id.value))!!.total)
            assertThrows(DocumentIdTypeMismatchException::class.java) { session.load<Invoice>(Sku("text")) }
        }
    }

    @Test
    fun a_nullable_value_class_member_is_erased_too_and_null_is_its_empty_value() {
        // Kotlin boxes a nullable value class only when what it wraps is a primitive or is itself nullable. An id
        // wraps a UUID, text or a day, so `InvoiceId?` is still the underlying type on the JVM, with null for null.
        val mapping = store.mappingFor(Draft::class.java)
        assertEquals(UUID::class.java, mapping.idType, "erased, as the non-null member is")

        val draft = Draft(text = "notes")
        store.lightweightSession().use { session ->
            session.store(draft)
            assertNotNull(draft.id, "null is the empty value, and the member is settable: assigned at the call")
            session.saveChanges()
        }

        store.querySession().use { session ->
            assertEquals("notes", session.load<Draft>(draft.id!!)!!.text)
            assertEquals("notes", session.load<Draft>(draft.id!!.value)!!.text)
            assertEquals(draft.id, session.load<Draft>(draft.id!!)!!.id)
        }
        assertEquals(listOf(draft.id!!.value.toString()), ids("mt_doc_draft"))
    }

    // ---------------------------------------------------------------- an id of the wrong type

    @Test
    fun an_id_of_another_type_is_refused_by_every_call_that_takes_one() {
        store.lightweightSession().use { session ->
            val refused = assertThrows(DocumentIdTypeMismatchException::class.java) { session.load<DailyTotal>(UUID.randomUUID()) }
            assertEquals(DailyTotal::class.java, refused.documentType)
            assertEquals(LocalDate::class.java, refused.idType)
            assertEquals(UUID::class.java, refused.givenType)
            assertEquals("The id of a ${DailyTotal::class.java.name} is a java.time.LocalDate, not a java.util.UUID", refused.message)

            assertThrows(DocumentIdTypeMismatchException::class.java) { session.loadMany<DailyTotal>(listOf(LocalDate.of(2026, 1, 1), "2026-01-02")) }
            assertThrows(DocumentIdTypeMismatchException::class.java) { session.checkExists<DailyTotal>("2026-01-02") }
            assertThrows(DocumentIdTypeMismatchException::class.java) { session.delete<DailyTotal>(20260102) }
            assertThrows(DocumentIdTypeMismatchException::class.java) { session.createBatchQuery().load(DailyTotal::class.java, "2026-01-02") }
            assertFalse(session.pendingChanges.hasOutstandingWork())
        }
    }
}

class DocumentIdKindsFixture : StoreFixture("documents_id_kinds") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(DailyTotal::class.java)
            .registerDocumentType(OptionalDay::class.java)
            .registerDocumentType(DayBook::class.java)
            .registerDocumentType(TenantDay::class.java)
            .registerDocumentType(Invoice::class.java)
            .registerDocumentType(Product::class.java)
            .registerDocumentType(Draft::class.java)
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
    }
}
