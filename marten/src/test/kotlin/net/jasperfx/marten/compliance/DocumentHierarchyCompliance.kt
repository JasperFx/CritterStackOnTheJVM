package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceHierarchiesFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceBus
import net.jasperfx.marten.compliance.model.ComplianceTruck
import net.jasperfx.marten.compliance.model.ComplianceVehicle
import net.jasperfx.marten.delete
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Document hierarchies: a root type and its sub-classes in one table, each row read back as the class it was
 * stored as.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentHierarchyCompliance.cs`, JasperFx 3.35.0. The facts
 * that load and delete by id are here. The ones that query (`Query<T>()`, `DeleteWhere`) come with
 * `query-where-order`; the ledger lists them there.
 */
class DocumentHierarchyCompliance : DocumentStorageComplianceSuite<ComplianceHierarchiesFixture>(ComplianceHierarchiesFixture::class.java) {
    private val car1 = ComplianceVehicle(id = UUID.randomUUID(), make = "Ford")
    private val car2 = ComplianceVehicle(id = UUID.randomUUID(), make = "Honda")
    private val truck1 = ComplianceTruck(id = UUID.randomUUID(), make = "Daf", axles = 3)
    private val truck2 = ComplianceTruck(id = UUID.randomUUID(), make = "Volvo", axles = 2)
    private val bus1 = ComplianceBus(id = UUID.randomUUID(), make = "Dennis", seats = 70)
    private val bus2 = ComplianceBus(id = UUID.randomUUID(), make = "Volvo", seats = 50)

    private fun loadData() = persist(car1, car2, truck1, truck2, bus1, bus2)

    /** Shouldly's `ShouldBeOfType<T>()`: exactly that class, and the value as it. */
    private inline fun <reified T : Any> shouldBeOfType(value: Any?): T {
        assertSame(T::class.java, shouldNotBeNull(value).javaClass)
        return value as T
    }

    // ---- load ----

    // Marten persist_and_load_for_hierarchy_Tests.persist_and_load_subclass
    @Test
    fun persist_and_load_subclass() {
        persist(truck1)

        val query = querySession()
        val asRoot = shouldNotBeNull(query.load(ComplianceVehicle::class.java, truck1.id))
        val truck = shouldBeOfType<ComplianceTruck>(asRoot)
        assertEquals("Daf", truck.make)
        assertEquals(3, truck.axles)

        val asSubClass = shouldNotBeNull(query.load(ComplianceTruck::class.java, truck1.id))
        assertEquals(3, asSubClass.axles)
    }

    // Marten persist_and_load_for_hierarchy_Tests.persist_and_load_top_level
    @Test
    fun persist_and_load_top_level() {
        persist(car1)

        val loaded = shouldBeOfType<ComplianceVehicle>(querySession().load(ComplianceVehicle::class.java, car1.id))
        assertEquals("Ford", loaded.make)
    }

    // Fisher document_hierarchies.loading_a_subclass_by_another_subclass_id_returns_null
    @Test
    fun loading_a_subclass_by_another_subclass_id_returns_null() {
        loadData()

        val query = querySession()
        assertNull(query.load(ComplianceBus::class.java, truck1.id))
        assertNull(query.load(ComplianceTruck::class.java, car1.id))
    }

    // Polecat document_hierarchy_tests.load_many_returns_mixed_types
    @Test
    fun load_many_through_the_root_returns_mixed_types() {
        loadData()

        val loaded = querySession().loadMany(ComplianceVehicle::class.java, listOf(car1.id, truck1.id, bus1.id))

        assertEquals(3, loaded.size)
        shouldBeOfType<ComplianceVehicle>(loaded.single { it.id == car1.id })
        assertEquals(3, shouldBeOfType<ComplianceTruck>(loaded.single { it.id == truck1.id }).axles)
        assertEquals(70, shouldBeOfType<ComplianceBus>(loaded.single { it.id == bus1.id }).seats)
    }

    // ---- delete ----

    // Marten persist_and_load_for_hierarchy_Tests.persist_and_delete_subclass
    @Test
    fun persist_and_delete_subclass_by_document() {
        persist(truck1)

        lightweightSession().use { session ->
            session.delete(truck1)
            session.saveChanges()
        }

        val query = querySession()
        assertNull(query.load(ComplianceVehicle::class.java, truck1.id))
        assertNull(query.load(ComplianceTruck::class.java, truck1.id))
    }

    // Marten persist_and_load_for_hierarchy_Tests.persist_and_delete_subclass_2
    @Test
    fun persist_and_delete_subclass_by_id() {
        persist(truck1)

        lightweightSession().use { session ->
            session.delete<ComplianceTruck>(truck1.id)
            session.saveChanges()
        }

        val query = querySession()
        assertNull(query.load(ComplianceVehicle::class.java, truck1.id))
        assertNull(query.load(ComplianceTruck::class.java, truck1.id))
    }

    // Marten persist_and_load_for_hierarchy_Tests.persist_and_delete_top and persist_and_delete_top_2
    @Test
    fun persist_and_delete_top_level() {
        persist(car1, car2)

        lightweightSession().use { session ->
            session.delete<ComplianceVehicle>(car1.id)
            session.delete(car2)
            session.saveChanges()
        }

        val query = querySession()
        assertNull(query.load(ComplianceVehicle::class.java, car1.id))
        assertNull(query.load(ComplianceVehicle::class.java, car2.id))
    }
}
