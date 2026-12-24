package net.jasperfx.marten.compliance

import net.jasperfx.marten.DocumentIdTypeMismatchException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.BillNumber
import net.jasperfx.marten.compliance.model.ComplianceBill
import net.jasperfx.marten.compliance.model.ComplianceParcel
import net.jasperfx.marten.compliance.model.ComplianceVoucher
import net.jasperfx.marten.compliance.model.CouponCode
import net.jasperfx.marten.compliance.model.ParcelNumber
import net.jasperfx.marten.compliance.model.VoucherCode
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.UUID

/**
 * The suite's configuration: `compliance_strong_typed_ids` with the bill, the parcel and the voucher. C#'s
 * `RegisterValueType` has no JVM counterpart: a type that wraps one value is found by itself.
 */
class ComplianceStrongTypedIdsFixture : StoreFixture("compliance_strong_typed_ids") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceBill::class.java)
            .registerDocumentType(ComplianceParcel::class.java)
            .registerDocumentType(ComplianceVoucher::class.java)
    }
}

/**
 * Documents keyed by strong-typed identifiers wrapping an `int`, a `long` and a `string` (jasperfx#1471): assignment,
 * load, insert and update, delete, existence, and the refusal of an identity of the wrong type. A document's identity
 * may be a small value type around one primitive, and the store unwraps it wherever an identity is used.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/StrongTypedDocumentIdCompliance.cs`, JasperFx 3.35.0. The
 * suite's gate, `SupportsStrongTypedNumericAndStringIds`, is dropped: the store has all three backings. Its facts on
 * the identity in a LINQ query wait for the query model.
 */
class StrongTypedDocumentIdCompliance :
    DocumentStorageComplianceSuite<ComplianceStrongTypedIdsFixture>(ComplianceStrongTypedIdsFixture::class.java) {
    private fun voucher(description: String) =
        ComplianceVoucher(id = VoucherCode("voucher-" + UUID.randomUUID().toString().replace("-", "")), description = description)

    private fun <T : Any> load(type: Class<T>, id: Any): T? = store.querySession().use { it.load(type, id) }

    // ------------------------------------------------------------ assignment

    // Marten int_based_document_operations.store_document_will_assign_the_identity; Polecat
    // store_document_will_assign_the_identity and store_assigns_hilo_ids
    @Test
    fun an_int_backed_identity_left_at_default_is_assigned() {
        val bills = (0 until 5).map { ComplianceBill(customer = "C$it") }

        persist(*bills.toTypedArray())

        for (bill in bills) assertTrue(bill.id.value > 0)
        assertEquals(5, bills.map { it.id }.distinct().size)
    }

    // Marten long_based_document_operations.store_document_will_assign_the_identity; Polecat the same
    @Test
    fun a_long_backed_identity_left_at_default_is_assigned() {
        val parcels = (0 until 5).map { ComplianceParcel(destination = "D$it") }

        persist(*parcels.toTypedArray())

        for (parcel in parcels) assertTrue(parcel.id.value > 0L)
        assertEquals(5, parcels.map { it.id }.distinct().size)
    }

    // Marten check_exists_with_int_strong_typed_id_hit stores an explicit Order2Id(42)
    @Test
    fun an_assigned_numeric_identity_is_kept() {
        val bill = ComplianceBill(id = BillNumber(424242), customer = "Kept")
        val parcel = ComplianceParcel(id = ParcelNumber(5_000_000_000L), destination = "Kept")

        persist(bill)
        persist(parcel)

        assertEquals(BillNumber(424242), bill.id)
        assertEquals("Kept", shouldNotBeNull(load(ComplianceBill::class.java, BillNumber(424242))).customer)
        assertEquals("Kept", shouldNotBeNull(load(ComplianceParcel::class.java, ParcelNumber(5_000_000_000L))).destination)
    }

    // ------------------------------------------------------------ load

    // Marten and Polecat {int,long,string}_based_document_operations.load_document
    @Test
    fun load_by_each_backing() {
        val bill = ComplianceBill(customer = "Acme")
        val parcel = ComplianceParcel(destination = "Leeds")
        val code = voucher("Ten off")
        persist(bill)
        persist(parcel)
        persist(code)

        val loadedBill = shouldNotBeNull(load(ComplianceBill::class.java, bill.id))
        assertEquals(bill.id, loadedBill.id)
        assertEquals("Acme", loadedBill.customer)

        val loadedParcel = shouldNotBeNull(load(ComplianceParcel::class.java, parcel.id))
        assertEquals(parcel.id, loadedParcel.id)
        assertEquals("Leeds", loadedParcel.destination)

        val loadedVoucher = shouldNotBeNull(load(ComplianceVoucher::class.java, code.id))
        assertEquals(code.id, loadedVoucher.id)
        assertEquals("Ten off", loadedVoucher.description)
    }

    @Test
    fun load_of_a_missing_identity_returns_null() {
        assertNull(load(ComplianceBill::class.java, BillNumber(987654)))
        assertNull(load(ComplianceParcel::class.java, ParcelNumber(987654L)))
        assertNull(load(ComplianceVoucher::class.java, VoucherCode("nothing-here")))
    }

    // ------------------------------------------------------------ insert, update, delete

    // Marten and Polecat {int,long,string}_based_document_operations.insert_a_document_smoke_test
    @Test
    fun insert_with_each_backing() {
        val bill = ComplianceBill(customer = "Inserted")
        val parcel = ComplianceParcel(destination = "Inserted")
        val code = voucher("Inserted")

        lightweightSession().use { session ->
            session.insert(bill)
            session.insert(parcel)
            session.insert(code)
            session.saveChanges()
        }

        assertEquals("Inserted", shouldNotBeNull(load(ComplianceBill::class.java, bill.id)).customer)
        assertEquals("Inserted", shouldNotBeNull(load(ComplianceParcel::class.java, parcel.id)).destination)
        assertEquals("Inserted", shouldNotBeNull(load(ComplianceVoucher::class.java, code.id)).description)
    }

    // Polecat {int,long,string}_based_document_operations.update_a_document_smoke_test (Marten's copy asserts nothing)
    @Test
    fun update_with_each_backing() {
        val bill = ComplianceBill(customer = "Original")
        val parcel = ComplianceParcel(destination = "Original")
        val code = voucher("Original")
        persist(bill)
        persist(parcel)
        persist(code)

        bill.customer = "Updated"
        parcel.destination = "Updated"
        code.description = "Updated"
        lightweightSession().use { session ->
            session.update(bill)
            session.update(parcel)
            session.update(code)
            session.saveChanges()
        }

        assertEquals("Updated", shouldNotBeNull(load(ComplianceBill::class.java, bill.id)).customer)
        assertEquals("Updated", shouldNotBeNull(load(ComplianceParcel::class.java, parcel.id)).destination)
        assertEquals("Updated", shouldNotBeNull(load(ComplianceVoucher::class.java, code.id)).description)
    }

    // Marten and Polecat {int,long,string}_based_document_operations.delete_by_document
    @Test
    fun delete_by_document_with_each_backing() {
        val bill = ComplianceBill(customer = "Delete")
        val parcel = ComplianceParcel(destination = "Delete")
        val code = voucher("Delete")
        persist(bill)
        persist(parcel)
        persist(code)

        lightweightSession().use { session ->
            session.delete(bill)
            session.delete(parcel)
            session.delete(code)
            session.saveChanges()
        }

        assertNull(load(ComplianceBill::class.java, bill.id))
        assertNull(load(ComplianceParcel::class.java, parcel.id))
        assertNull(load(ComplianceVoucher::class.java, code.id))
    }

    // Marten check_exists_with_strong_typed_ids (int, long and string, hit and miss); Polecat
    // string_based_document_operations.check_exists_with_wrapper_id
    @Test
    fun check_exists_with_each_backing() {
        val bill = ComplianceBill(customer = "Exists")
        val parcel = ComplianceParcel(destination = "Exists")
        val code = voucher("Exists")
        persist(bill)
        persist(parcel)
        persist(code)

        val query = querySession()

        assertTrue(query.checkExists(ComplianceBill::class.java, bill.id))
        assertTrue(query.checkExists(ComplianceParcel::class.java, parcel.id))
        assertTrue(query.checkExists(ComplianceVoucher::class.java, code.id))

        assertFalse(query.checkExists(ComplianceBill::class.java, BillNumber(999999)))
        assertFalse(query.checkExists(ComplianceParcel::class.java, ParcelNumber(999999L)))
        assertFalse(query.checkExists(ComplianceVoucher::class.java, VoucherCode("missing")))
    }

    // ------------------------------------------------------------ the wrong identity type

    /**
     * The wrapped primitive is the mistake `LoadAsync(object)`'s own remarks name: it compiles and has to fail with
     * the store's identity-type mismatch rather than answer null.
     */
    // Marten {int,long}_based_document_operations.throw_id_mismatch_when_wrong (1, 1L and "something")
    @ParameterizedTest
    @MethodSource("wrongIdentities")
    fun loading_an_int_backed_document_by_the_wrong_type_is_refused(id: Any) {
        val query = querySession()

        assertThrows(DocumentIdTypeMismatchException::class.java) { query.load(ComplianceBill::class.java, id) }
    }

    // Marten {int,long,string}_based_document_operations.can_not_use_just_guid_as_id and
    // can_not_use_another_guid_based_strong_typed_id_as_id
    @Test
    fun loading_by_a_guid_or_another_wrapper_is_refused() {
        val query = querySession()

        assertThrows(DocumentIdTypeMismatchException::class.java) {
            query.load(ComplianceParcel::class.java, UUID.randomUUID())
        }
        assertThrows(DocumentIdTypeMismatchException::class.java) {
            query.load(ComplianceVoucher::class.java, CouponCode(UUID.randomUUID()))
        }
    }

    companion object {
        /** C#'s `[InlineData(1)]`, `[InlineData(1L)]` and `[InlineData("something")]`, in that order. */
        @JvmStatic fun wrongIdentities(): List<Any> = listOf(1, 1L, "something")
    }
}
