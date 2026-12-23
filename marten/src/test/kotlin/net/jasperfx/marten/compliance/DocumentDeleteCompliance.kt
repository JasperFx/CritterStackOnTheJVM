package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceDocumentsFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceGadget
import net.jasperfx.marten.compliance.model.ComplianceWidget
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * `delete(document)` and `delete(type, id)`.
 *
 * Soft deletes are deliberately not covered. A store may implement deletion however it likes as long as a deleted
 * document stops being visible through `load`; the contract is about visibility, not about rows.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentDeleteCompliance.cs`, JasperFx 3.35.0. Its five
 * `DeleteWhere` facts take a predicate and wait for the query model.
 */
class DocumentDeleteCompliance : DocumentStorageComplianceSuite<ComplianceDocumentsFixture>(ComplianceDocumentsFixture::class.java) {
    @Test
    fun delete_by_entity() {
        val id = UUID.randomUUID()
        val widget = ComplianceWidget(id = id, name = "Doomed")
        persist(widget)

        lightweightSession().use { session ->
            session.delete(widget)
            session.saveChanges()
        }

        assertNull(querySession().load(ComplianceWidget::class.java, id))
    }

    @Test
    fun delete_by_guid_identity() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Doomed"))

        lightweightSession().use { session ->
            session.delete(ComplianceWidget::class.java, id)
            session.saveChanges()
        }

        assertNull(querySession().load(ComplianceWidget::class.java, id))
    }

    @Test
    fun delete_by_string_identity() {
        persist(ComplianceGadget(id = "gadget-doomed", kind = "lever"))

        lightweightSession().use { session ->
            session.delete(ComplianceGadget::class.java, "gadget-doomed")
            session.saveChanges()
        }

        assertNull(querySession().load(ComplianceGadget::class.java, "gadget-doomed"))
    }

    @Test
    fun deleting_a_missing_identity_is_a_no_op() {
        val session = lightweightSession()
        session.delete(ComplianceWidget::class.java, UUID.randomUUID())
        session.delete(ComplianceGadget::class.java, "never-existed")
        session.saveChanges()
    }

    @Test
    fun delete_is_not_applied_until_save_changes() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Still here"))

        val session = lightweightSession()
        session.delete(ComplianceWidget::class.java, id)

        querySession().use { before ->
            assertNotNull(before.load(ComplianceWidget::class.java, id))
        }

        session.saveChanges()

        assertNull(querySession().load(ComplianceWidget::class.java, id))
    }
}
