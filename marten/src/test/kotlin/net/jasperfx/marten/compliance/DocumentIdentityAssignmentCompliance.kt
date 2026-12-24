package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceIdentityAssignmentFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceCounter
import net.jasperfx.marten.compliance.model.ComplianceTally
import net.jasperfx.marten.compliance.model.ComplianceWidget
import net.jasperfx.marten.compliance.model.EMPTY_GUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * What `store` does with an identity the caller left at its default: a Guid is assigned, and an identity the caller
 * set is kept (jasperfx#1471).
 *
 * Assignment is read back after `saveChanges`: Marten and Polecat assign during `Store`, as this store does, but the
 * contract only promises the document carries its identity once committed.
 *
 * **Left in the stores:** which Guid algorithm is used (sequential, CombGuid, version 4), HiLo block sizes, floors and
 * configuration, custom id strategies and identity annotations: all store configuration.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentIdentityAssignmentCompliance.cs`, JasperFx 3.35.0. The
 * gate of its three facts on int and long identities, `SupportsNumericIdentityAssignment`, is dropped: the store
 * draws them from a HiLo sequence, as Marten does.
 */
class DocumentIdentityAssignmentCompliance :
    DocumentStorageComplianceSuite<ComplianceIdentityAssignmentFixture>(ComplianceIdentityAssignmentFixture::class.java) {
    // Polecat plain_guid_id_assignment_tests.store_assigns_a_new_guid_when_id_is_empty
    @Test
    fun store_assigns_a_new_guid_when_the_id_is_empty() {
        val widget = ComplianceWidget(name = "Unassigned")
        assertEquals(EMPTY_GUID, widget.id)

        persist(widget)

        assertNotEquals(EMPTY_GUID, widget.id)

        val loaded = querySession().load(ComplianceWidget::class.java, widget.id)
        assertNotNull(loaded)
        assertEquals("Unassigned", loaded!!.name)
    }

    // Polecat plain_guid_id_assignment_tests.store_preserves_an_explicitly_set_guid
    @Test
    fun store_preserves_an_explicitly_set_guid() {
        val id = UUID.randomUUID()
        val widget = ComplianceWidget(id = id, name = "Explicit")

        persist(widget)

        assertEquals(id, widget.id)

        assertNotNull(querySession().load(ComplianceWidget::class.java, id))
    }

    // Marten CombGuidIdGenerationTests.guid_id_generation_assigns_random_version_4_guids (all assigned, all distinct;
    // the version nibble is the Guid strategy's, which stays in Marten)
    @Test
    fun many_guids_assigned_in_one_session_are_distinct() {
        val widgets = (0 until 20).map { ComplianceWidget(name = "W$it") }

        persist(*widgets.toTypedArray())

        assertTrue(widgets.all { it.id != EMPTY_GUID })
        assertEquals(widgets.size, widgets.map { it.id }.distinct().size)

        assertNotNull(querySession().load(ComplianceWidget::class.java, widgets[0].id))
    }

    // Polecat hilo_sequence_tests.can_store_and_load_int_id_document
    @Test
    fun an_int_identity_left_at_zero_is_assigned() {
        val counter = ComplianceCounter(name = "Test Int")
        assertEquals(0, counter.id)

        persist(counter)

        assertTrue(counter.id > 0)

        val loaded = shouldNotBeNull(querySession().load(ComplianceCounter::class.java, counter.id))
        assertEquals("Test Int", loaded.name)
        assertEquals(counter.id, loaded.id)
    }

    // Polecat hilo_sequence_tests.can_store_and_load_long_id_document
    @Test
    fun a_long_identity_left_at_zero_is_assigned() {
        val tally = ComplianceTally(name = "Test Long")
        assertEquals(0L, tally.id)

        persist(tally)

        assertTrue(tally.id > 0L)

        val loaded = shouldNotBeNull(querySession().load(ComplianceTally::class.java, tally.id))
        assertEquals("Test Long", loaded.name)
        assertEquals(tally.id, loaded.id)
    }

    /** Three identities taken in one session come from one HiLo block, so they are consecutive. */
    // Polecat hilo_sequence_tests.sequential_ids_are_generated; Marten hilo_tests
    @Test
    fun sequential_ids_are_generated() {
        val first = ComplianceCounter(name = "First")
        val second = ComplianceCounter(name = "Second")
        val third = ComplianceCounter(name = "Third")

        lightweightSession().use { session ->
            session.store(first)
            session.store(second)
            session.store(third)
            session.saveChanges()
        }

        assertTrue(first.id > 0)
        assertEquals(first.id + 1, second.id)
        assertEquals(second.id + 1, third.id)
    }
}
