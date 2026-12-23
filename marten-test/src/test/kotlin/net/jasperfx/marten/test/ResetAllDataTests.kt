package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.StoreTesting
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

internal data class Seeded(val id: UUID = UUID.randomUUID(), var name: String = "")
internal data class Scratch(val id: UUID = UUID.randomUUID(), var name: String = "")

private val ADA: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
private val BOB: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b2")

/** A fixture with initial data: two sets, the second of which counts how often it ran. */
class SeededFixture : StoreFixture("marten_test_seeded") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(Seeded::class.java).registerDocumentType(Scratch::class.java)
    }

    override fun initialize(store: DocumentStore) {
        store.advanced.clean.completelyRemoveAll()
    }

    override fun initialData(): List<InitialData> = listOf(
        InitialData { store -> store.lightweightSession().use { it.store(Seeded(ADA, "ada")); it.saveChanges() } },
        InitialData { store ->
            populated.incrementAndGet()
            store.lightweightSession().use { it.store(Seeded(BOB, "bob")); it.saveChanges() }
        },
    )

    companion object {
        val populated = AtomicInteger()
    }
}

/**
 * Reset-all-data and the initial-data sets (#36): Marten's `Advanced.ResetAllData()` and `IInitialData`, which the
 * JVM keeps in the test-support module.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ResetAllDataTests : StoreContext<SeededFixture>(SeededFixture::class.java) {
    private fun count(table: String): Long = Rows.count(fixture.schemaName, table)

    @Test
    @Order(1)
    fun the_initial_data_is_stored_when_the_fixtures_store_is_first_built() {
        assertEquals("ada", session.load(Seeded::class.java, ADA)!!.name)
        assertEquals("bob", session.load(Seeded::class.java, BOB)!!.name)
        assertEquals(1, SeededFixture.populated.get(), "once, with the store")
    }

    @Test
    @Order(2)
    fun a_reset_deletes_every_document_and_event_and_stores_the_initial_data_again() {
        val extra = Seeded(name = "extra")
        session.store(extra, Scratch(name = "scratch"), Seeded(ADA, "renamed"))
        session.saveChanges()
        store.storage.ensureEventStorageExists()
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), 3)
        assertEquals(3L, count("mt_events"))
        val before = SeededFixture.populated.get()

        resetAllData()

        assertEquals(2L, count("mt_doc_seeded"))
        assertEquals(0L, count("mt_doc_scratch"))
        assertEquals(0L, count("mt_events"))
        assertEquals(0L, count("mt_streams"))
        closeSession()
        assertEquals("ada", session.load(Seeded::class.java, ADA)!!.name, "back to what the set stores")
        assertNull(session.load(Seeded::class.java, extra.id))
        assertEquals(before + 1, SeededFixture.populated.get())
    }

    @Test
    @Order(3)
    fun the_sets_given_to_a_reset_run_in_order_on_the_emptied_store() {
        val order = ArrayList<String>()
        val first = InitialData { target ->
            order += "first sees ${Rows.count(fixture.schemaName, "mt_doc_seeded")}"
            target.lightweightSession().use { it.store(Seeded(name = "one")); it.saveChanges() }
        }
        val second = InitialData { order += "second sees ${Rows.count(fixture.schemaName, "mt_doc_seeded")}" }

        StoreData.resetAllData(store, first, second)

        assertEquals(listOf("first sees 0", "second sees 1"), order)
        assertNull(session.load(Seeded::class.java, ADA), "only the sets handed over: the fixture's own were not asked for")
    }

    @Test
    @Order(4)
    fun a_set_that_fails_fails_the_reset_and_the_sets_before_it_stay() {
        val failing = InitialData { throw IllegalStateException("no seed today") }
        val kept = InitialData { target -> target.lightweightSession().use { it.store(Seeded(BOB, "bob")); it.saveChanges() } }

        val failure = assertThrows(IllegalStateException::class.java) { StoreData.resetAllData(store, listOf(kept, failing)) }

        assertEquals("no seed today", failure.message)
        assertNotNull(session.load(Seeded::class.java, BOB))
    }

    @Test
    @Order(5)
    fun populate_stores_the_sets_and_deletes_nothing() {
        val scratch = Scratch(name = "kept")
        session.store(scratch)
        session.saveChanges()

        StoreData.populate(store, listOf(InitialData { target -> target.lightweightSession().use { it.store(Seeded(ADA, "ada")); it.saveChanges() } }))

        assertNotNull(session.load(Scratch::class.java, scratch.id))
        assertEquals("ada", session.load(Seeded::class.java, ADA)!!.name)
    }
}
