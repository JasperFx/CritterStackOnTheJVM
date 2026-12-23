package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceDocumentsFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceGadget
import net.jasperfx.marten.compliance.model.ComplianceWidget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Session semantics: what the store hands back, and where the transaction boundary is.
 *
 * The load-bearing assertion here is [changes_are_invisible_until_save_changes]. Every other operation in the
 * contract is meaningless without it: a store that flushed on `store` would pass the load and delete suites and
 * still be unusable by a consumer that relies on a unit of work.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentSessionCompliance.cs`, JasperFx 3.35.0.
 */
class DocumentSessionCompliance : DocumentStorageComplianceSuite<ComplianceDocumentsFixture>(ComplianceDocumentsFixture::class.java) {
    @Test
    fun lightweight_session_round_trips_a_document() {
        val id = UUID.randomUUID()

        lightweightSession().use { session ->
            session.store(ComplianceWidget(id = id, name = "Sprocket", color = "red", weight = 4))
            session.saveChanges()
        }

        val loaded = querySession().load(ComplianceWidget::class.java, id)

        assertNotNull(loaded)
        assertEquals("Sprocket", loaded!!.name)
        assertEquals("red", loaded.color)
        assertEquals(4, loaded.weight)
    }

    @Test
    fun changes_are_invisible_until_save_changes() {
        val id = UUID.randomUUID()

        val session = lightweightSession()
        session.store(ComplianceWidget(id = id, name = "Uncommitted"))

        querySession().use { other ->
            assertNull(other.load(ComplianceWidget::class.java, id))
        }

        session.saveChanges()

        assertNotNull(querySession().load(ComplianceWidget::class.java, id))
    }

    @Test
    fun abandoning_a_session_without_saving_discards_the_work() {
        val id = UUID.randomUUID()

        lightweightSession().use { session ->
            session.store(ComplianceWidget(id = id, name = "Never saved"))
            // deliberately no saveChanges
        }

        assertNull(querySession().load(ComplianceWidget::class.java, id))
    }

    @Test
    fun save_changes_with_no_pending_work_is_a_no_op() {
        val session = lightweightSession()
        session.saveChanges()
        session.saveChanges()
    }

    @Test
    fun saving_twice_does_not_replay_the_first_batch() {
        val id = UUID.randomUUID()

        val session = lightweightSession()
        session.store(ComplianceWidget(id = id, name = "First", weight = 1))
        session.saveChanges()

        session.store(ComplianceWidget(id = id, name = "Second", weight = 2))
        session.saveChanges()

        val loaded = querySession().load(ComplianceWidget::class.java, id)

        assertNotNull(loaded)
        assertEquals("Second", loaded!!.name)
        assertEquals(2, loaded.weight)
    }

    @Test
    fun sessions_are_independent_units_of_work() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()

        val one = lightweightSession()
        val two = lightweightSession()

        one.store(ComplianceWidget(id = first, name = "One"))
        two.store(ComplianceWidget(id = second, name = "Two"))

        one.saveChanges()

        querySession().use { query ->
            assertNotNull(query.load(ComplianceWidget::class.java, first))
            assertNull(query.load(ComplianceWidget::class.java, second))
        }

        two.saveChanges()

        assertNotNull(querySession().load(ComplianceWidget::class.java, second))
    }

    @Test
    fun a_query_session_can_read_every_document_type() {
        val widgetId = UUID.randomUUID()
        persist(ComplianceWidget(id = widgetId, name = "Widget"))
        persist(ComplianceGadget(id = "gadget-1", kind = "lever"))

        val query = querySession()

        assertNotNull(query.load(ComplianceWidget::class.java, widgetId))
        assertNotNull(query.load(ComplianceGadget::class.java, "gadget-1"))
    }
}
