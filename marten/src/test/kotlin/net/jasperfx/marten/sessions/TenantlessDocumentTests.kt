package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.load
import net.jasperfx.marten.loadMany
import net.jasperfx.marten.test.OneOffConfigurationsContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class GlobalDoc(var id: UUID = UUID.randomUUID(), var label: String = "")

class TenantedDoc(var id: UUID = UUID.randomUUID(), var label: String = "")

/**
 * Marten's `Bug_4947_for_tenant_tenantless_documents` (#49), by name: a document of a type with no tenant is one
 * document whichever tenant of a session asks for it. A snapshot of a store with single tenancy is one.
 */
class TenantlessDocumentTests : OneOffConfigurationsContext("sessions_tenantless") {
    private fun mixedStore(): DocumentStore = storeOptions { options -> options.document(TenantedDoc::class.java) { it.multiTenanted() } }

    @Test
    fun pending_tenantless_document_is_visible_through_for_tenant() {
        store.identitySession().use { session ->
            val doc = GlobalDoc(label = "foo")
            session.store(doc)
            assertSame(doc, session.forTenant("bar").load<GlobalDoc>(doc.id))
        }
    }

    @Test
    fun pending_tenantless_document_is_visible_through_load_many_for_tenant() {
        store.identitySession().use { session ->
            val one = GlobalDoc(label = "one")
            val two = GlobalDoc(label = "two")
            session.store(one, two)
            assertEquals(listOf("one", "two"), session.forTenant("bar").loadMany<GlobalDoc>(listOf(one.id, two.id)).map { it.label }.sorted())
        }
    }

    @Test
    fun committed_tenantless_document_resolves_to_the_same_instance_across_tenants() {
        val doc = GlobalDoc(label = "global")
        store.lightweightSession().use { it.store(doc); it.saveChanges() }

        store.identitySession().use { session ->
            val viaA = session.forTenant("a").load<GlobalDoc>(doc.id)!!
            assertEquals("global", viaA.label)
            assertSame(viaA, session.forTenant("b").load<GlobalDoc>(doc.id))
            assertSame(viaA, session.load<GlobalDoc>(doc.id))
        }
    }

    @Test
    fun tenantless_document_stored_through_for_tenant_is_visible_to_the_parent_session() {
        store.identitySession().use { session ->
            val doc = GlobalDoc(label = "foo")
            session.forTenant("a").store(doc)
            assertSame(doc, session.load<GlobalDoc>(doc.id))
            assertSame(doc, session.forTenant("b").load<GlobalDoc>(doc.id))
        }
    }

    @Test
    fun conjoined_documents_stay_isolated_per_tenant() {
        val store = mixedStore()
        val id = UUID.randomUUID()
        for (tenant in listOf("a", "b")) store.lightweightSession(tenant).use { it.store(TenantedDoc(id, "tenant-$tenant")); it.saveChanges() }

        store.identitySession("a").use { session ->
            val a = session.forTenant("a").load<TenantedDoc>(id)!!
            val b = session.forTenant("b").load<TenantedDoc>(id)!!
            assertEquals(listOf("tenant-a", "tenant-b"), listOf(a.label, b.label))
            assertNotSame(a, b)
        }
    }

    @Test
    fun mixed_store_shares_only_the_tenancy_neutral_document() {
        val store = mixedStore()
        val global = GlobalDoc(label = "global")
        val id = UUID.randomUUID()
        store.lightweightSession("a").use { it.store(global); it.store(TenantedDoc(id, "tenant-a")); it.saveChanges() }
        store.lightweightSession("b").use { it.store(TenantedDoc(id, "tenant-b")); it.saveChanges() }

        store.identitySession("a").use { session ->
            val globalViaA = session.forTenant("a").load<GlobalDoc>(global.id)
            val tenantedViaA = session.forTenant("a").load<TenantedDoc>(id)!!
            assertSame(globalViaA, session.forTenant("b").load<GlobalDoc>(global.id))
            assertEquals(listOf("tenant-a", "tenant-b"), listOf(tenantedViaA.label, session.forTenant("b").load<TenantedDoc>(id)!!.label))
        }
    }

    /** The JVM's own: the version one tenant's session read is the one the document is saved at through another. */
    @Test
    fun the_version_of_a_tenantless_document_is_known_to_every_tenant_of_the_session() {
        val store = storeOptions { options -> options.document(GlobalDoc::class.java) { it.useOptimisticConcurrency(true) } }
        val doc = GlobalDoc(label = "first")
        store.lightweightSession().use { it.store(doc); it.saveChanges() }

        store.lightweightSession().use { session ->
            val read = session.forTenant("a").load<GlobalDoc>(doc.id)!!
            read.label = "second"
            session.forTenant("b").store(read)
            session.saveChanges()
            assertEquals(session.versionFor(read), session.forTenant("a").versionFor(read))

            store.lightweightSession().use { other -> other.store(other.load<GlobalDoc>(doc.id)!!); other.saveChanges() }
            session.forTenant("a").store(read)
            assertThrows(net.jasperfx.ConcurrencyException::class.java) { session.saveChanges() }
        }
    }
}
