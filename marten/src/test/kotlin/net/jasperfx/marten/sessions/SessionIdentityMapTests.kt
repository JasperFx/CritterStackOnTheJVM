package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.ejectAllOfType
import net.jasperfx.marten.load
import net.jasperfx.marten.loadMany
import net.jasperfx.marten.useIdentityMapFor
import net.jasperfx.marten.test.StoreContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The identity map's rules (#33), one test each. Marten's `identity_map_mechanics`, `ejecting_a_document`,
 * `ejecting_all_pending_changes`, `eject_all_of_type` and the `UseIdentityMapFor` cases, with documents stored
 * through the test-only storage.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SessionIdentityMapTests : StoreContext<IdentityMapSessions>(IdentityMapSessions::class.java) {

    private fun seeded(name: String = "seeded") = Target(name = name).also { fixture.seed(it) }

    @Test
    fun a_lightweight_session_keeps_no_identity_map() {
        val target = seeded()
        store.lightweightSession().use { session ->
            val first = session.load<Target>(target.id)!!
            val second = session.load<Target>(target.id)!!
            assertNotSame(first, second)
            assertEquals(2, session.requestCount, "every load asks the database")
        }
    }

    @Test
    fun an_identity_session_returns_one_instance_per_id_and_asks_once() {
        val target = seeded()
        store.identitySession().use { session ->
            val first = session.load<Target>(target.id)!!
            assertSame(first, session.load<Target>(target.id))
            assertEquals(1, session.requestCount, "the second load came from the identity map")
            assertNull(session.load<Target>(UUID.randomUUID()), "a missing document is not remembered as missing")
            assertNull(session.load<Target>(UUID.randomUUID()))
            assertEquals(3, session.requestCount)
        }
    }

    @Test
    fun loadMany_takes_what_the_map_holds_and_reads_only_the_rest() {
        val a = seeded("a"); val b = seeded("b"); val c = seeded("c")
        store.identitySession().use { session ->
            val heldA = session.load<Target>(a.id)!!
            val all = session.loadMany<Target>(listOf(a.id, b.id, c.id))
            assertEquals(2, session.requestCount)
            assertSame(heldA, all[0], "documents the map holds come first, as the same instances")
            assertEquals(setOf("b", "c"), all.drop(1).map { it.name }.toSet())
            // everything is in the map now: no round trip, and the same instances
            val again = session.loadMany<Target>(listOf(c.id, a.id, b.id))
            assertEquals(2, session.requestCount)
            assertEquals(all.toSet().size, 3)
            for (document in again) assertTrue(all.any { it === document })
            assertSame(all.first { it.id == b.id }, session.load<Target>(b.id))
        }
    }

    @Test
    fun after_storing_a_copy_the_map_holds_the_stored_copy() {
        val target = seeded("original")
        store.identitySession().use { session ->
            val loaded = session.load<Target>(target.id)!!
            val copy = loaded.copy(name = "the copy")
            session.storeDocument(copy)
            assertSame(copy, session.load<Target>(target.id), "the stored copy replaced the loaded instance")
            assertEquals(1, session.requestCount)
            session.saveChanges()
            assertSame(copy, session.load<Target>(target.id), "the map outlives the save")
        }
        store.querySession().use { assertEquals("the copy", it.load<Target>(target.id)!!.name) }
    }

    @Test
    fun a_stored_document_is_in_the_map_before_it_is_saved() {
        store.identitySession().use { session ->
            val fresh = Target(name = "fresh")
            session.storeDocument(fresh)
            assertSame(fresh, session.load<Target>(fresh.id))
            assertEquals(0, session.requestCount)
        }
    }

    @Test
    fun useIdentityMapFor_gives_one_type_an_identity_map_in_a_lightweight_session() {
        val target = seeded(); val invoice = Invoice(total = 5).also { fixture.seed(it) }
        store.lightweightSession().use { session ->
            session.useIdentityMapFor<Target>()
            assertSame(session.load<Target>(target.id), session.load<Target>(target.id))
            assertNotSame(session.load<Invoice>(invoice.id), session.load<Invoice>(invoice.id))
            assertEquals(3, session.requestCount)
        }
    }

    @Test
    fun eject_takes_a_document_out_of_the_map_and_out_of_the_pending_work() {
        val target = seeded("kept-in-the-database")
        store.identitySession().use { session ->
            val loaded = session.load<Target>(target.id)!!
            loaded.name = "changed"
            val other = Target(name = "other")
            session.storeDocument(loaded)
            session.storeDocument(other)
            session.eject(loaded)
            assertEquals(listOf<Any>(other), session.pendingChanges.updated(), "only the ejected document's write is gone")
            session.saveChanges()
            val reloaded = session.load<Target>(target.id)!!
            assertNotSame(loaded, reloaded, "the map no longer holds it")
            assertEquals("kept-in-the-database", reloaded.name, "and its change was never written")
            assertSame(other, session.load<Target>(other.id))
        }
    }

    @Test
    fun eject_in_a_lightweight_session_drops_the_pending_write() {
        store.lightweightSession().use { session ->
            val target = Target(name = "never"); val kept = Target(name = "kept")
            session.storeDocument(target); session.storeDocument(kept)
            session.eject(target)
            session.saveChanges()
            assertNull(session.load<Target>(target.id))
            assertEquals("kept", session.load<Target>(kept.id)!!.name)
        }
    }

    @Test
    fun ejectAllOfType_forgets_one_type_and_leaves_the_others() {
        val target = seeded(); val invoice = Invoice(total = 9).also { fixture.seed(it) }
        store.identitySession().use { session ->
            val heldTarget = session.load<Target>(target.id)!!
            val heldInvoice = session.load<Invoice>(invoice.id)!!
            session.storeDocument(Target(name = "pending-target"))
            session.storeDocument(Invoice(total = 10))
            session.ejectAllOfType<Target>()
            assertEquals(1, session.pendingChanges.operations().size)
            assertTrue(session.pendingChanges.operationsFor(Target::class.java).isEmpty())
            assertNotSame(heldTarget, session.load<Target>(target.id))
            assertSame(heldInvoice, session.load<Invoice>(invoice.id))
        }
    }

    @Test
    fun ejectAllPendingChanges_discards_the_work_and_keeps_the_map() {
        val target = seeded()
        val before = fixture.rows(fixture.targetsTable)
        store.identitySession().use { session ->
            val held = session.load<Target>(target.id)!!
            session.storeDocument(Target(name = "discarded"))
            session.queueSqlCommand("select 1")
            session.ejectAllPendingChanges()
            assertFalse(session.pendingChanges.hasOutstandingWork())
            session.saveChanges()
            assertSame(held, session.load<Target>(target.id))
            assertEquals(1, session.requestCount, "nothing was saved and nothing re-read")
        }
        assertEquals(before, fixture.rows(fixture.targetsTable))
    }

    @Test
    fun a_session_for_another_tenant_has_an_identity_map_of_its_own() {
        val note = TenantNote(text = "alpha's")
        store.identitySession("alpha").use { session ->
            session.storeDocument(note)
            session.saveChanges()
            assertSame(note, session.load<TenantNote>(note.id))
            val beta = session.forTenant("beta")
            assertNull(beta.load<TenantNote>(note.id), "marten#4801: the same id under another tenant is another document")
            assertSame(beta, session.forTenant("beta"), "one session per tenant, kept")
            assertSame(session, session.forTenant("alpha"), "the session's own tenant is the session itself")
            assertSame(session, beta.forTenant("alpha"))
            assertSame(note, session.forTenant("alpha").load<TenantNote>(note.id))
        }
    }

    @Test
    fun a_batched_load_reads_from_and_fills_the_identity_map() {
        val a = seeded("a"); val b = seeded("b")
        store.identitySession().use { session ->
            val heldA = session.load<Target>(a.id)!!
            val batch = session.createBatchQuery()
            val batchedA = batch.load<Target>(a.id)
            val batchedB = batch.load<Target>(b.id)
            val many = batch.loadMany<Target>(listOf(a.id, b.id))
            batch.execute()
            assertSame(heldA, batchedA.get())
            assertSame(batchedB.get(), session.load<Target>(b.id))
            assertEquals(2, many.get().size)
            assertSame(heldA, many.get().first { it.id == a.id })
            assertSame(batchedB.get(), many.get().first { it.id == b.id }, "two reads of one id in one batch give one instance")
            assertEquals(2, session.requestCount)

            // a batch the map answers completely makes no round trip
            val second = session.createBatchQuery()
            val again = second.load<Target>(a.id)
            second.execute()
            assertSame(heldA, again.get())
            assertEquals(2, session.requestCount)
        }
    }

    @Test
    fun the_aggregate_identity_map_serves_fetch_for_writing_in_any_session() {
        val id = UUID.randomUUID(); val aggregate = Target(id = id, name = "aggregate")
        // on by default, and kept by a lightweight session too: Marten's Events.UseIdentityMapForAggregates
        assertTrue(store.options.events.useIdentityMapForAggregates)
        store.lightweightSession().use { session ->
            val impl = session as SessionImpl
            assertNull(impl.tryGetAggregateFromIdentityMap(Target::class.java, id))
            impl.storeAggregateInIdentityMap(Target::class.java, id, aggregate)
            assertSame(aggregate, impl.tryGetAggregateFromIdentityMap(Target::class.java, id))
            assertNull(session.load<Target>(id), "a lightweight session's load still asks the database")
            impl.ejectAggregateFromIdentityMap(Target::class.java, id)
            assertNull(impl.tryGetAggregateFromIdentityMap(Target::class.java, id))
        }
        store.identitySession().use { session ->
            (session as SessionImpl).storeAggregateInIdentityMap(Target::class.java, id, aggregate)
            assertSame(aggregate, session.load<Target>(id), "in an identity session it is the identity map")
        }
        val off = sessionStore("sessions_identity") { it.events { e -> e.useIdentityMapForAggregates(false) } }
        off.lightweightSession().use { session ->
            val impl = session as SessionImpl
            impl.storeAggregateInIdentityMap(Target::class.java, id, aggregate)
            assertNull(impl.tryGetAggregateFromIdentityMap(Target::class.java, id))
        }
    }
}

/** The shared store of [SessionIdentityMapTests]. */
class IdentityMapSessions : SessionsFixture("sessions_identity")
