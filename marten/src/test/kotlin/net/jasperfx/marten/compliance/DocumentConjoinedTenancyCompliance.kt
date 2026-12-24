package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceConjoinedDocumentsFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceGadget
import net.jasperfx.marten.compliance.model.ComplianceLedgerEntry
import net.jasperfx.marten.compliance.model.ComplianceShipment
import net.jasperfx.marten.compliance.model.ComplianceWidget
import net.jasperfx.weasel.ConcurrencyException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Conjoined tenancy for documents: one table, a tenant id on every row, and a session that sees and writes its own
 * tenant's rows. The same id is a different document in each tenant, for `load`, for the version guard and for the
 * revision count, and a write through `forTenant` lands in that tenant and commits with the session it came from.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentConjoinedTenancyCompliance.cs`, JasperFx 3.35.0. The
 * facts that read through `Query` or delete with a predicate wait for the query model, as do the two facts of
 * `DocumentConjoinedTenancyCompliance.OrPredicates.cs`.
 */
class DocumentConjoinedTenancyCompliance :
    DocumentStorageComplianceSuite<ComplianceConjoinedDocumentsFixture>(ComplianceConjoinedDocumentsFixture::class.java) {
    private companion object {
        const val TENANT_A = "acme"
        const val TENANT_B = "globex"
        const val TENANT_C = "initech"
    }

    /** C#'s `PersistForAsync`. */
    private fun persistFor(tenantId: String, vararg documents: Any) {
        store.lightweightSession(tenantId).use { session ->
            session.store(*documents)
            session.saveChanges()
        }
    }

    /** One widget id stored under tenants A and B, and a second widget under A alone. */
    private fun arrangeSharedWidget(): UUID {
        val shared = UUID.randomUUID()
        persistFor(TENANT_A,
            ComplianceWidget(id = shared, name = "Shared", color = TENANT_A, weight = 1),
            ComplianceWidget(id = UUID.randomUUID(), name = "OnlyA", color = TENANT_A, weight = 2))
        persistFor(TENANT_B, ComplianceWidget(id = shared, name = "Shared", color = TENANT_B, weight = 10))
        return shared
    }

    @Test
    fun load_of_a_shared_id_returns_the_session_tenants_document() {
        val shared = arrangeSharedWidget()
        val sharedKey = "shared-gadget"
        persistFor(TENANT_A, ComplianceGadget(id = sharedKey, kind = TENANT_A, weight = 1))
        persistFor(TENANT_B, ComplianceGadget(id = sharedKey, kind = TENANT_B, weight = 10))

        // C# also loads through its boxed `LoadAsync(object)` overload: the JVM's `load` takes the id as Any, so
        // there is one path
        store.querySession(TENANT_A).use { a ->
            assertEquals(TENANT_A, shouldNotBeNull(a.load(ComplianceWidget::class.java, shared)).color)
            assertEquals(TENANT_A, shouldNotBeNull(a.load(ComplianceGadget::class.java, sharedKey)).kind)
        }

        val b = querySession(TENANT_B)
        assertEquals(TENANT_B, shouldNotBeNull(b.load(ComplianceWidget::class.java, shared)).color)
        assertEquals(TENANT_B, shouldNotBeNull(b.load(ComplianceGadget::class.java, sharedKey)).kind)
    }

    @Test
    fun load_of_another_tenants_id_returns_null() {
        val shared = arrangeSharedWidget()

        assertNull(querySession(TENANT_C).load(ComplianceWidget::class.java, shared))
    }

    @Test
    fun writes_through_a_tenant_scope_land_in_that_tenant_and_commit_with_the_session() {
        val shared = UUID.randomUUID()
        val onlyB = UUID.randomUUID()

        store.lightweightSession(TENANT_A).use { session ->
            session.store(ComplianceWidget(id = shared, name = "A", color = TENANT_A, weight = 1))

            val b = session.forTenant(TENANT_B)
            b.store(ComplianceWidget(id = shared, name = "B", color = TENANT_B, weight = 10))
            b.insert(ComplianceWidget(id = onlyB, name = "OnlyB", color = TENANT_B, weight = 11))

            session.saveChanges()
        }

        store.querySession(TENANT_A).use { a ->
            assertEquals("A", shouldNotBeNull(a.load(ComplianceWidget::class.java, shared)).name)
            assertNull(a.load(ComplianceWidget::class.java, onlyB))
        }

        val read = querySession(TENANT_B)
        assertEquals("B", shouldNotBeNull(read.load(ComplianceWidget::class.java, shared)).name)
        assertEquals("OnlyB", shouldNotBeNull(read.load(ComplianceWidget::class.java, onlyB)).name)
    }

    @Test
    fun update_and_store_objects_through_a_tenant_scope_target_that_tenant() {
        val shared = arrangeSharedWidget()
        val gadget = UUID.randomUUID().toString()

        store.lightweightSession(TENANT_A).use { session ->
            val b = session.forTenant(TENANT_B)
            b.update(ComplianceWidget(id = shared, name = "Revised", color = TENANT_B, weight = 20))
            // C#'s `StoreObjects`: on the JVM `store` takes any mix of types, here as a collection
            b.store(listOf<Any>(ComplianceGadget(id = gadget, kind = TENANT_B, weight = 1)))

            session.saveChanges()
        }

        store.querySession(TENANT_A).use { a ->
            assertEquals("Shared", shouldNotBeNull(a.load(ComplianceWidget::class.java, shared)).name)
            assertNull(a.load(ComplianceGadget::class.java, gadget))
        }

        val read = querySession(TENANT_B)
        assertEquals("Revised", shouldNotBeNull(read.load(ComplianceWidget::class.java, shared)).name)
        shouldNotBeNull(read.load(ComplianceGadget::class.java, gadget))
    }

    @Test
    fun a_tenant_scope_writes_nothing_unless_the_session_saves() {
        val id = UUID.randomUUID()

        store.lightweightSession(TENANT_A).use { session ->
            session.forTenant(TENANT_B).store(ComplianceWidget(id = id, name = "Abandoned", color = TENANT_B))
        }

        assertNull(querySession(TENANT_B).load(ComplianceWidget::class.java, id))
    }

    @Test
    fun optimistic_concurrency_is_scoped_to_the_tenant_for_a_shared_id() {
        val shared = UUID.randomUUID()
        persistFor(TENANT_A, ComplianceShipment(id = shared, supplier = TENANT_A, status = "new"))
        persistFor(TENANT_B, ComplianceShipment(id = shared, supplier = TENANT_B, status = "new"))

        // the stale instance is read first, on its own session, and not written until the end: a committed store
        // writes the new version back onto the instance it stored, so "stale" has to be a separately loaded one
        val staleForA = store.querySession(TENANT_A).use { reader -> shouldNotBeNull(reader.load(ComplianceShipment::class.java, shared)) }

        // move A's version on through a different instance, so A's stored version and B's now disagree
        store.lightweightSession(TENANT_A).use { a ->
            val winner = shouldNotBeNull(a.load(ComplianceShipment::class.java, shared))
            winner.status = "advanced"
            a.store(winner)
            a.saveChanges()
        }

        // B's write conflicts with nothing and must succeed: a guard that ignored the tenant would find no row
        store.lightweightSession(TENANT_B).use { b ->
            val theirs = shouldNotBeNull(b.load(ComplianceShipment::class.java, shared))
            theirs.status = "shipped"
            b.store(theirs)
            b.saveChanges()
        }

        store.querySession(TENANT_B).use { b ->
            assertEquals("shipped", shouldNotBeNull(b.load(ComplianceShipment::class.java, shared)).status)
        }

        // the other direction: the guard still has teeth inside a tenant
        store.lightweightSession(TENANT_A).use { stale ->
            staleForA.status = "stale"
            stale.store(staleForA)
            assertThrows(ConcurrencyException::class.java) { stale.saveChanges() }
        }

        // and the refusal was not partially applied
        assertEquals("advanced", shouldNotBeNull(querySession(TENANT_A).load(ComplianceShipment::class.java, shared)).status)
    }

    @Test
    fun numeric_revisions_are_counted_per_tenant_for_a_shared_id() {
        val shared = UUID.randomUUID()
        persistFor(TENANT_A, ComplianceLedgerEntry(id = shared, customer = TENANT_A, amount = 1))

        // move A to revision 3, so a store counting per id would hand B's first insert a 4
        repeat(2) {
            store.lightweightSession(TENANT_A).use { a ->
                val mine = shouldNotBeNull(a.load(ComplianceLedgerEntry::class.java, shared))
                mine.version++
                a.store(mine)
                a.saveChanges()
            }
        }

        persistFor(TENANT_B, ComplianceLedgerEntry(id = shared, customer = TENANT_B, amount = 100))

        store.querySession(TENANT_B).use { b ->
            val theirs = shouldNotBeNull(b.load(ComplianceLedgerEntry::class.java, shared))
            assertEquals(100, theirs.amount)
            assertEquals(1, theirs.version)
        }

        val stillMine = shouldNotBeNull(querySession(TENANT_A).load(ComplianceLedgerEntry::class.java, shared))
        assertEquals(1, stillMine.amount)
        assertEquals(3, stillMine.version)
    }
}
