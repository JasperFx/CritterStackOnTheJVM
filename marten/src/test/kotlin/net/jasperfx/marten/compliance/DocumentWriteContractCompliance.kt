package net.jasperfx.marten.compliance

import net.jasperfx.documents.DocumentChangeSet
import net.jasperfx.documents.DocumentSaveListener
import net.jasperfx.documents.DocumentSessionOperations
import net.jasperfx.marten.NonExistentDocumentException
import net.jasperfx.marten.compliance.fixture.ComplianceDocumentsFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceCoupon
import net.jasperfx.marten.compliance.model.ComplianceGadget
import net.jasperfx.marten.compliance.model.ComplianceWidget
import net.jasperfx.marten.compliance.model.CouponCode
import net.jasperfx.weasel.AggregateFailureException
import net.jasperfx.weasel.DocumentAlreadyExistsException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * jasperfx#1469: the members of the shared document contract that no running fact checked: `insert`, `update`,
 * `checkExists`, storing a mix of types as each one's runtime type (C#'s `StoreObjects`), and `addSaveListener`.
 *
 * Ported from Marten's `document_inserts` (`can_insert_all_new_documents`, `insert_sad_path`), `document_updates`
 * (`can_update_existing_documents`, `update_sad_path`) and `check_document_exists`, and from Fisher's
 * `shared_session_hooks` (fisher#581) for the mixed store and the save listener.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentWriteContractCompliance.cs`, JasperFx 3.35.0. The
 * save-listener facts are gated in C# by `SupportsSharedSaveListeners`; this store's sessions take save listeners, so
 * the gate is dropped.
 */
class DocumentWriteContractCompliance : DocumentStorageComplianceSuite<ComplianceDocumentsFixture>(ComplianceDocumentsFixture::class.java) {
    /** C#'s `shouldFailWithAsync`: the failure, or the one of its kind among several failures of one commit. */
    private fun <T : Throwable> shouldFailWith(expected: Class<T>, action: () -> Unit): T {
        val exception = assertThrows(Exception::class.java) { action() }
        val found = if (exception is AggregateFailureException) exception.failures.firstOrNull(expected::isInstance)
        else exception.takeIf(expected::isInstance)
        assertNotNull(found) { "Expected ${expected.name}, but the commit failed with ${exception.javaClass.name}: ${exception.message}" }
        return expected.cast(found)
    }

    // ---- Insert ----

    @Test
    fun insert_stores_documents_that_do_not_exist_yet() {
        val widget = ComplianceWidget(id = UUID.randomUUID(), name = "Inserted", weight = 3)
        val gadget = ComplianceGadget(id = "inserted-gadget", kind = "lever")

        lightweightSession().use { session ->
            session.insert(widget)
            session.insert(gadget)
            session.saveChanges()
        }

        val query = querySession()
        assertEquals("Inserted", query.load(ComplianceWidget::class.java, widget.id)!!.name)
        assertEquals("lever", query.load(ComplianceGadget::class.java, gadget.id)!!.kind)
    }

    @Test
    fun insert_of_an_identity_that_exists_fails_and_keeps_the_stored_document() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Original"))

        lightweightSession().use { session ->
            session.insert(ComplianceWidget(id = id, name = "Duplicate"))

            // Insert is the call that refuses a duplicate; an upsert would quietly overwrite it
            shouldFailWith(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
        }

        assertEquals("Original", querySession().load(ComplianceWidget::class.java, id)!!.name)
    }

    // ---- Update ----

    @Test
    fun update_replaces_a_document_that_exists() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Before", weight = 1))

        lightweightSession().use { session ->
            session.update(ComplianceWidget(id = id, name = "After", weight = 2))
            session.saveChanges()
        }

        val loaded = querySession().load(ComplianceWidget::class.java, id)!!
        assertEquals("After", loaded.name)
        assertEquals(2, loaded.weight)
    }

    @Test
    fun update_of_a_document_that_does_not_exist_fails_and_stores_nothing() {
        val id = UUID.randomUUID()

        lightweightSession().use { session ->
            session.update(ComplianceWidget(id = id, name = "Nowhere"))

            // Update is the call that refuses a missing document; an upsert would quietly create it
            shouldFailWith(NonExistentDocumentException::class.java) { session.saveChanges() }
        }

        assertNull(querySession().load(ComplianceWidget::class.java, id))
    }

    // ---- checkExists ----

    @Test
    fun check_exists_finds_a_stored_document_by_each_identity_style() {
        val widgetId = UUID.randomUUID()
        val couponId = CouponCode(UUID.randomUUID())
        persist(ComplianceWidget(id = widgetId, name = "Present"))
        persist(ComplianceGadget(id = "present-gadget", kind = "cam"))
        persist(ComplianceCoupon(id = couponId, description = "Present"))

        val query = querySession()

        assertTrue(query.checkExists(ComplianceWidget::class.java, widgetId))
        assertTrue(query.checkExists(ComplianceGadget::class.java, "present-gadget"))
        assertTrue(query.checkExists(ComplianceCoupon::class.java, couponId))
    }

    @Test
    fun check_exists_is_false_for_a_document_that_was_never_stored() {
        val query = querySession()

        assertFalse(query.checkExists(ComplianceWidget::class.java, UUID.randomUUID()))
        assertFalse(query.checkExists(ComplianceGadget::class.java, "missing-gadget"))
        assertFalse(query.checkExists(ComplianceCoupon::class.java, CouponCode(UUID.randomUUID())))
    }

    // ---- StoreObjects ----

    /**
     * C#'s `StoreObjects`. The JVM has no separate untyped call: `store` takes any mix of types and stores each as
     * its runtime class, which is what this pins.
     */
    @Test
    fun store_objects_stores_each_document_as_its_runtime_type() {
        val widget = ComplianceWidget(id = UUID.randomUUID(), name = "Mixed", weight = 7)
        val gadget = ComplianceGadget(id = "mixed-gadget", kind = "pawl")
        val coupon = ComplianceCoupon(id = CouponCode(UUID.randomUUID()), description = "Mixed")

        lightweightSession().use { session ->
            // Held as Any, so nothing but the runtime type can say where each one goes
            session.store(listOf<Any>(widget, gadget, coupon))
            session.saveChanges()
        }

        val query = querySession()
        assertEquals(7, query.load(ComplianceWidget::class.java, widget.id)!!.weight)
        assertEquals("pawl", query.load(ComplianceGadget::class.java, gadget.id)!!.kind)
        assertEquals("Mixed", query.load(ComplianceCoupon::class.java, coupon.id)!!.description)
    }

    // ---- addSaveListener ----

    @Test
    fun a_save_listener_brackets_the_commit() {
        val id = UUID.randomUUID()
        val listener = RecordingSaveListener { existsElsewhere(id) }

        lightweightSession().use { session ->
            session.addSaveListener(listener)
            session.store(ComplianceWidget(id = id, name = "Bracketed"))
            session.saveChanges()
        }

        assertEquals(listOf("before", "after"), listener.hooks)
        // Not written when the before hook ran; committed and visible elsewhere when the after hook ran
        assertEquals(listOf(false, true), listener.seen)
    }

    @Test
    fun a_save_listener_runs_on_every_save_of_the_session() {
        val listener = RecordingSaveListener()

        lightweightSession().use { session ->
            session.addSaveListener(listener)

            session.store(ComplianceWidget(id = UUID.randomUUID(), name = "One"))
            session.saveChanges()

            session.store(ComplianceWidget(id = UUID.randomUUID(), name = "Two"))
            session.saveChanges()
        }

        assertEquals(listOf("before", "after", "before", "after"), listener.hooks)
    }

    /**
     * `afterCommit` is after a successful commit only: a listener announcing a rolled-back transaction would
     * announce work the database never took.
     */
    @Test
    fun a_save_listener_is_not_told_about_a_commit_that_failed() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Original"))
        val listener = RecordingSaveListener()

        lightweightSession().use { session ->
            session.addSaveListener(listener)
            session.insert(ComplianceWidget(id = id, name = "Duplicate"))

            shouldFailWith(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
        }

        assertFalse(listener.hooks.contains("after"))
    }

    private fun existsElsewhere(id: UUID): Boolean =
        store.querySession().use { it.checkExists(ComplianceWidget::class.java, id) }

    private class RecordingSaveListener(private val probe: (() -> Boolean)? = null) : DocumentSaveListener {
        val hooks = ArrayList<String>()
        val seen = ArrayList<Boolean>()
        var onBefore: ((DocumentSessionOperations) -> Unit)? = null

        override fun beforeSaveChanges(session: DocumentSessionOperations) {
            hooks.add("before")
            onBefore?.invoke(session)
            probe?.let { seen.add(it()) }
        }

        override fun afterCommit(session: DocumentSessionOperations, commit: DocumentChangeSet) {
            hooks.add("after")
            probe?.let { seen.add(it()) }
        }
    }
}
