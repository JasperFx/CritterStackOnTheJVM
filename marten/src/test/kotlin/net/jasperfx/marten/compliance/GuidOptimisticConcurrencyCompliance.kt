package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceConcurrencyFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceShipment
import net.jasperfx.marten.compliance.model.ComplianceWidget
import net.jasperfx.marten.compliance.model.CompliancePallet
import net.jasperfx.marten.compliance.model.EMPTY_GUID
import net.jasperfx.weasel.ConcurrencyException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Optimistic concurrency on a Guid version. A versioned document is stamped at its first write; an instance loaded
 * in one session may be stored through another, because the version it was loaded at travels on the instance; a
 * stale instance is refused and the winner stands; and a write that went through moves the instance's own version
 * on, so the same instance can be stored again.
 *
 * The first half is over a type whose version member is annotated (C#: `IVersioned`), the second over a type whose
 * version member the configuration names (C#: `MapVersionTo`).
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/GuidOptimisticConcurrencyCompliance.cs`, JasperFx 3.35.0.
 */
class GuidOptimisticConcurrencyCompliance : DocumentStorageComplianceSuite<ComplianceConcurrencyFixture>(ComplianceConcurrencyFixture::class.java) {
    private fun store(document: Any) {
        store.lightweightSession().use { session ->
            session.store(document)
            session.saveChanges()
        }
    }

    private fun storeShouldBeRefused(document: Any): ConcurrencyException = assertThrows(ConcurrencyException::class.java) { store(document) }

    private fun load(id: UUID): ComplianceShipment =
        store.querySession().use { query -> shouldNotBeNull(query.load(ComplianceShipment::class.java, id)) }

    private fun aShipment(supplier: String = "Acme", status: String = "draft"): UUID {
        val id = UUID.randomUUID()
        store(ComplianceShipment(id = id, supplier = supplier, status = status))
        return id
    }

    @Test
    fun a_versioned_document_can_be_created() {
        val id = aShipment()

        val stored = load(id)

        assertEquals("Acme", stored.supplier)
        assertEquals("draft", stored.status)
        assertNotEquals(EMPTY_GUID, stored.version,
            "The store committed a versioned document without stamping a version, so there is nothing for a later write to be guarded against.")
    }

    @Test
    fun a_document_loaded_in_one_session_can_be_stored_through_another() {
        val id = aShipment()

        // request 1 loads
        val loaded = load(id)

        // request 2 writes, through a session that has never seen this row
        loaded.status = "shipped"
        store(loaded)

        assertEquals("shipped", load(id).status)
    }

    @Test
    fun a_stale_instance_is_refused_and_the_winner_stands() {
        val id = aShipment()

        // two independent reads of the same row, each in its own session
        val first = load(id)
        val second = load(id)

        first.status = "shipped"
        store(first)

        second.status = "cancelled"
        storeShouldBeRefused(second)

        // refused rather than partially applied
        assertEquals("shipped", load(id).status)
    }

    @Test
    fun a_successful_write_moves_the_instances_own_version_on() {
        val id = aShipment()

        val shipment = load(id)
        val loadedVersion = shipment.version

        shipment.status = "shipped"
        store(shipment)

        assertNotEquals(loadedVersion, shipment.version,
            "The store committed a write without moving the instance's version on, so storing the same instance again guards on a version that is no longer current.")

        // the consequence, which is the reason the write-back matters
        shipment.status = "delivered"
        store(shipment)

        assertEquals("delivered", load(id).status)
    }

    @Test
    fun a_type_with_no_version_member_is_unguarded() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Gear", color = "red", weight = 3))

        store.querySession().use { query ->
            val loaded = shouldNotBeNull(query.load(ComplianceWidget::class.java, id))
            loaded.color = "blue"
            persist(loaded)
        }

        // the same stale instance again: still no guard, because this type never declared one
        store.querySession().use { query ->
            val stale = shouldNotBeNull(query.load(ComplianceWidget::class.java, id))
            stale.weight = 9
            persist(stale)
        }

        val widget = shouldNotBeNull(querySession().load(ComplianceWidget::class.java, id))
        assertEquals(9, widget.weight)
    }

    // ---- the mapped member ----

    private fun loadPallet(id: UUID): CompliancePallet =
        store.querySession().use { query -> shouldNotBeNull(query.load(CompliancePallet::class.java, id)) }

    private fun aPallet(): UUID {
        val id = UUID.randomUUID()
        store(CompliancePallet(id = id, carrier = "Acme", status = "draft"))
        return id
    }

    @Test
    fun a_mapped_version_member_is_stamped_and_read_back() {
        val id = aPallet()

        val stored = loadPallet(id)

        assertEquals("Acme", stored.carrier)
        assertNotEquals(EMPTY_GUID, stored.etag,
            "The store committed a document whose version is mapped onto a member and left that member at its default, so a later write has nothing to be guarded against.")
    }

    @Test
    fun a_mapped_version_document_loaded_in_one_session_can_be_stored_through_another() {
        val id = aPallet()

        val loaded = loadPallet(id)
        loaded.status = "shipped"
        store(loaded)

        assertEquals("shipped", loadPallet(id).status)
    }

    @Test
    fun a_stale_mapped_version_is_refused_and_the_winner_stands() {
        val id = aPallet()

        val first = loadPallet(id)
        val second = loadPallet(id)

        first.status = "shipped"
        store(first)

        second.status = "cancelled"
        storeShouldBeRefused(second)

        assertEquals("shipped", loadPallet(id).status)
    }

    @Test
    fun a_new_instance_with_a_default_mapped_version_still_inserts() {
        val pallet = CompliancePallet(id = UUID.randomUUID(), carrier = "Beta", status = "new")
        assertEquals(EMPTY_GUID, pallet.etag)

        store(pallet)

        assertEquals("Beta", loadPallet(pallet.id).carrier)
    }

    @Test
    fun a_successful_write_moves_the_mapped_member_on() {
        val id = aPallet()

        val pallet = loadPallet(id)
        val loadedEtag = pallet.etag

        pallet.status = "shipped"
        store(pallet)

        assertNotEquals(loadedEtag, pallet.etag,
            "The store committed a write without moving the mapped version member on, so storing the same instance again guards on a version that is no longer current.")

        pallet.status = "delivered"
        store(pallet)

        assertEquals("delivered", loadPallet(id).status)
    }
}
