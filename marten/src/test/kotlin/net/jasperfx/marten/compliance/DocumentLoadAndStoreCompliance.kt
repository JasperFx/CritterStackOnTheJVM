package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceDocumentsFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceCoupon
import net.jasperfx.marten.compliance.model.ComplianceGadget
import net.jasperfx.marten.compliance.model.ComplianceWidget
import net.jasperfx.marten.compliance.model.CouponCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * `store` and `load`: all three identity styles, the upsert semantics of `store`, and the miss case.
 *
 * `store` is an upsert on every Critter Stack store, not an insert: storing an identity that already exists replaces
 * it rather than throwing. That is the behavior consumers rely on and the one place three implementations could
 * plausibly read the contract differently, so it is asserted directly rather than left implicit.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentLoadAndStoreCompliance.cs`, JasperFx 3.35.0. Two facts
 * use the query model and wait for it (`store_accepts_many_documents_in_one_call`,
 * `storing_an_existing_identity_overwrites_it`).
 */
class DocumentLoadAndStoreCompliance : DocumentStorageComplianceSuite<ComplianceDocumentsFixture>(ComplianceDocumentsFixture::class.java) {
    @Test
    fun store_and_load_by_guid_identity() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Cog", color = "blue", weight = 11))

        val loaded = querySession().load(ComplianceWidget::class.java, id)

        assertNotNull(loaded)
        assertEquals(id, loaded!!.id)
        assertEquals("Cog", loaded.name)
    }

    @Test
    fun store_and_load_by_string_identity() {
        persist(ComplianceGadget(id = "gadget-42", kind = "ratchet", weight = 3))

        val loaded = querySession().load(ComplianceGadget::class.java, "gadget-42")

        assertNotNull(loaded)
        assertEquals("gadget-42", loaded!!.id)
        assertEquals("ratchet", loaded.kind)
    }

    @Test
    fun store_and_load_by_strong_typed_identity() {
        val id = CouponCode(UUID.randomUUID())
        persist(ComplianceCoupon(id = id, description = "Launch week", percentOff = 20))

        val loaded = querySession().load(ComplianceCoupon::class.java, id)

        assertNotNull(loaded)
        assertEquals(id, loaded!!.id)
        assertEquals("Launch week", loaded.description)
    }

    @Test
    fun load_returns_null_for_a_missing_strong_typed_identity() {
        assertNull(querySession().load(ComplianceCoupon::class.java, CouponCode(UUID.randomUUID())))
    }

    /**
     * The `object` overload is reached by a caller holding any identity in an `object`-typed local, not only by one
     * holding a wrapper, so it has to resolve a boxed canonical identity exactly as the typed overload does. On the
     * JVM `load` has the one form, which takes the id as `Any`, so this pins that a bare `UUID` and a bare `String`
     * held as `Any` resolve.
     */
    @Test
    fun the_object_overload_resolves_canonical_identities_too() {
        val widgetId = UUID.randomUUID()
        persist(ComplianceWidget(id = widgetId, name = "Boxed"))
        persist(ComplianceGadget(id = "gadget-boxed", kind = "spanner"))

        val query = querySession()

        val guidIdentity: Any = widgetId
        val widget = query.load(ComplianceWidget::class.java, guidIdentity)
        assertNotNull(widget)
        assertEquals("Boxed", widget!!.name)

        val stringIdentity: Any = "gadget-boxed"
        val gadget = query.load(ComplianceGadget::class.java, stringIdentity)
        assertNotNull(gadget)
        assertEquals("spanner", gadget!!.kind)
    }

    @Test
    fun load_returns_null_for_a_missing_guid_identity() {
        assertNull(querySession().load(ComplianceWidget::class.java, UUID.randomUUID()))
    }

    @Test
    fun load_returns_null_for_a_missing_string_identity() {
        assertNull(querySession().load(ComplianceGadget::class.java, "nothing-here"))
    }

    @Test
    fun load_many_by_guid_returns_the_documents_that_exist() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        persist(
            ComplianceWidget(id = a, name = "A"),
            ComplianceWidget(id = b, name = "B"),
            ComplianceWidget(id = UUID.randomUUID(), name = "Not asked for"),
        )

        // A missing id is omitted, a repeated id yields its document once, and order is not part of
        // the contract (jasperfx#930).
        val loaded = querySession().loadMany(ComplianceWidget::class.java, listOf(b, UUID.randomUUID(), a, b))

        assertEquals(listOf("A", "B"), loaded.map { it.name }.sorted())
    }

    @Test
    fun load_many_by_string_returns_the_documents_that_exist() {
        persist(
            ComplianceGadget(id = "many-1", kind = "ratchet"),
            ComplianceGadget(id = "many-2", kind = "spanner"),
            ComplianceGadget(id = "many-3", kind = "not asked for"),
        )

        val loaded = querySession().loadMany(ComplianceGadget::class.java, listOf("many-2", "nothing-here", "many-1", "many-2"))

        assertEquals(listOf("many-1", "many-2"), loaded.map { it.id }.sorted())
    }

    @Test
    fun load_many_with_no_ids_returns_an_empty_list() {
        val query = querySession()

        assertTrue(query.loadMany(ComplianceWidget::class.java, emptyList<UUID>()).isEmpty())
        assertTrue(query.loadMany(ComplianceGadget::class.java, emptyList<String>()).isEmpty())
    }

    /**
     * Past the parameter ceiling a `Contains` query hits on Polecat (about 2,100), which is a reason this member is
     * on the contract at all. Fisher's ceiling is higher still, so this only pins the one a store-agnostic caller is
     * most likely to meet first.
     */
    @Test
    fun load_many_is_not_bounded_by_a_query_parameter_ceiling() {
        val widgets = (0 until 2_500).map { ComplianceWidget(id = UUID.randomUUID(), name = "W$it") }

        lightweightSession().use { session ->
            session.store(widgets)
            session.saveChanges()
        }

        val loaded = querySession().loadMany(ComplianceWidget::class.java, widgets.map { it.id })

        assertEquals(widgets.size, loaded.size)
    }

    @Test
    fun storing_the_same_identity_twice_within_one_session_keeps_the_last_write() {
        val id = UUID.randomUUID()

        lightweightSession().use { session ->
            session.store(ComplianceWidget(id = id, name = "First"))
            session.store(ComplianceWidget(id = id, name = "Last"))
            session.saveChanges()
        }

        val loaded = querySession().load(ComplianceWidget::class.java, id)

        assertNotNull(loaded)
        assertEquals("Last", loaded!!.name)
    }

    @Test
    fun a_writable_session_can_read_as_well_as_write() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Readable"))

        val loaded = lightweightSession().load(ComplianceWidget::class.java, id)

        assertNotNull(loaded)
        assertEquals("Readable", loaded!!.name)
    }
}
