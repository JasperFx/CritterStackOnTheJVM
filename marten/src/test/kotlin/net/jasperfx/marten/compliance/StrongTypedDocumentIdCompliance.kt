package net.jasperfx.marten.compliance

import net.jasperfx.marten.DocumentIdTypeMismatchException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceVoucher
import net.jasperfx.marten.compliance.model.CouponCode
import net.jasperfx.marten.compliance.model.VoucherCode
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The suite's configuration: `compliance_strong_typed_ids` with the voucher. C# also registers `ComplianceBill` and
 * `ComplianceParcel`, whose ids wrap an `int` and a `long`: they come with numeric ids. C#'s `RegisterValueType` has
 * no JVM counterpart: a type that wraps one value is found by itself.
 */
class ComplianceStrongTypedIdsFixture : StoreFixture("compliance_strong_typed_ids") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceVoucher::class.java)
    }
}

/**
 * Strong-typed identifiers wrapping an `int`, a `long` or a `string` (jasperfx#1471): the facts every store's own
 * suite restated, hoisted once. A document's identity may be a small value type around one primitive, and the store
 * unwraps it wherever an identity is used: store, load, insert, update, delete, exists.
 *
 * On the JVM today only the string backing exists, so each fact below runs its string part and carries a marker for
 * the rest; the facts that are about the numeric backings alone are deferred in the ledger.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/StrongTypedDocumentIdCompliance.cs`, JasperFx 3.35.0. The
 * suite's gate, `SupportsStrongTypedNumericAndStringIds`, is dropped for the string backing.
 */
class StrongTypedDocumentIdCompliance :
    DocumentStorageComplianceSuite<ComplianceStrongTypedIdsFixture>(ComplianceStrongTypedIdsFixture::class.java) {
    private fun voucher(description: String) =
        ComplianceVoucher(id = VoucherCode("voucher-" + UUID.randomUUID().toString().replace("-", "")), description = description)

    private fun <T : Any> load(type: Class<T>, id: Any): T? = store.querySession().use { it.load(type, id) }

    // ------------------------------------------------------------ load

    // compliance-ledger: waits document-numeric-ids: the int and long backings
    @Test
    fun load_by_each_backing() {
        val code = voucher("Ten off")
        persist(code)

        val loadedVoucher = load(ComplianceVoucher::class.java, code.id)!!
        assertEquals(code.id, loadedVoucher.id)
        assertEquals("Ten off", loadedVoucher.description)
    }

    // compliance-ledger: waits document-numeric-ids: the int and long backings
    @Test
    fun load_of_a_missing_identity_returns_null() {
        assertNull(load(ComplianceVoucher::class.java, VoucherCode("nothing-here")))
    }

    // ------------------------------------------------------------ insert, update, delete

    // compliance-ledger: waits document-numeric-ids: the int and long backings
    @Test
    fun insert_with_each_backing() {
        val code = voucher("Inserted")

        lightweightSession().use { session ->
            session.insert(code)
            session.saveChanges()
        }

        assertEquals("Inserted", load(ComplianceVoucher::class.java, code.id)!!.description)
    }

    // compliance-ledger: waits document-numeric-ids: the int and long backings
    @Test
    fun update_with_each_backing() {
        val code = voucher("Original")
        persist(code)

        code.description = "Updated"

        lightweightSession().use { session ->
            session.update(code)
            session.saveChanges()
        }

        assertEquals("Updated", load(ComplianceVoucher::class.java, code.id)!!.description)
    }

    // compliance-ledger: waits document-numeric-ids: the int and long backings
    @Test
    fun delete_by_document_with_each_backing() {
        val code = voucher("Delete")
        persist(code)

        lightweightSession().use { session ->
            session.delete(code)
            session.saveChanges()
        }

        assertNull(load(ComplianceVoucher::class.java, code.id))
    }

    // compliance-ledger: waits document-numeric-ids: the int and long backings
    @Test
    fun check_exists_with_each_backing() {
        val code = voucher("Exists")
        persist(code)

        val query = querySession()

        assertTrue(query.checkExists(ComplianceVoucher::class.java, code.id))
        assertFalse(query.checkExists(ComplianceVoucher::class.java, VoucherCode("missing")))
    }

    // ------------------------------------------------------------ the wrong identity type

    // compliance-ledger: waits document-numeric-ids: the long-backed document loaded by a Guid
    @Test
    fun loading_by_a_guid_or_another_wrapper_is_refused() {
        val query = querySession()

        assertThrows(DocumentIdTypeMismatchException::class.java) {
            query.load(ComplianceVoucher::class.java, CouponCode(UUID.randomUUID()))
        }
    }
}
