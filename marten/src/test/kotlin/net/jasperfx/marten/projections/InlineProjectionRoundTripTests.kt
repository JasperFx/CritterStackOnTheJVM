package net.jasperfx.marten.projections

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.Moved
import net.jasperfx.marten.events.Started
import net.jasperfx.marten.events.VersionedThing
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * What a save with inline projections costs on the wire (#50), on a store over one connection. A save with no
 * projection is the composite and its commit: 2. Marten 10.7.0's own loads for the same saves are compared by
 * `ProjectionInteropTests`: one for each multi-stream projection whose events name a document, none for an event
 * projection that reads nothing, none for a flat table.
 */
class InlineProjectionRoundTripTests : StoreContext<InlineProjectionRoundTripsFixture>(InlineProjectionRoundTripsFixture::class.java) {
    private fun roundTripsOfASaveOf(vararg events: Any): Int = store.lightweightSession().use { session ->
        session.events.startStream(UUID.randomUUID(), *events)
        WireCounter.roundTripsOf { session.saveChanges() }
    }

    @Test
    fun a_save_whose_events_no_projection_takes_costs_no_more() {
        assertEquals(2, roundTripsOfASaveOf(LabelC("unrelated")))
    }

    @Test
    fun an_event_projection_that_loads_nothing_adds_no_round_trip() {
        assertEquals(2, roundTripsOfASaveOf(UserCreated("one"), UserCreated("two"), UserDeleted("one")))
    }

    @Test
    fun a_flat_table_projection_adds_no_round_trip() {
        assertEquals(2, roundTripsOfASaveOf(ValuesSet(1, 2, 3, 4), ValuesAdded(1, 1, 1, 1), ValuesSubtracted(2, 2, 2, 2)))
        assertEquals(2, roundTripsOfASaveOf(ValuesSet(1, 2, 3, 4), ValuesDeleted()))
    }

    @Test
    fun a_multi_stream_projection_loads_all_its_documents_in_one_round_trip() {
        val shelves = (1..20).map { "shelf-$it" }
        assertEquals(3, roundTripsOfASaveOf(*shelves.map { ShelfStocked(it, 1) }.toTypedArray()), "the documents, the composite and the COMMIT")
        assertEquals(3, roundTripsOfASaveOf(*shelves.map { ShelfStocked(it, 2) }.toTypedArray()))
        store.querySession().use { query -> for (shelf in shelves) assertEquals(3, query.load(Shelf::class.java, shelf)!!.items) }
    }

    @Test
    fun each_multi_stream_projection_that_takes_an_event_loads_for_itself() {
        assertEquals(4, roundTripsOfASaveOf(ShelfStocked("both", 1), RoomBooked(UUID.randomUUID(), 1, UUID.randomUUID(),
            java.time.LocalDate.of(2027, 1, 1), java.time.LocalDate.of(2027, 1, 5))))
    }

    @Test
    fun an_identity_session_that_holds_the_documents_loads_nothing() {
        store.identitySession().use { session ->
            session.events.startStream(UUID.randomUUID(), ShelfStocked("held", 1))
            session.saveChanges()
            session.events.startStream(UUID.randomUUID(), ShelfStocked("held", 2))
            assertEquals(2, WireCounter.roundTripsOf { session.saveChanges() })
        }
        store.querySession().use { assertEquals(3, it.load(Shelf::class.java, "held")!!.items) }
    }

    @Test
    fun a_snapshot_beside_them_costs_what_it_costs_alone() {
        val id = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(VersionedThing::class.java, id, Started())
            assertEquals(2, WireCounter.roundTripsOf { session.saveChanges() })
            session.events.append(id, Moved())
            assertEquals(3, WireCounter.roundTripsOf { session.saveChanges() })
        }
    }
}

/** The store of [InlineProjectionRoundTripTests], over one connection. The schema is dropped and created once per run. */
class InlineProjectionRoundTripsFixture : StoreFixture("projections_round_trips") {
    private val connection = SingleConnectionDataSource()

    override fun dataSource(): javax.sql.DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.projections {
            it.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE)
            it.add(ShelfProjection(), ProjectionLifecycle.INLINE)
            it.add(RoomNightProjection(), ProjectionLifecycle.INLINE)
            it.add(SimpleCreatorProjection(), ProjectionLifecycle.INLINE)
            it.add(WriteTableByStreamProjection("values", UUID::class.java), ProjectionLifecycle.INLINE)
        }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        // the store's first use of the events and of each projection's table checks their schema, on connections of its own
        store.lightweightSession().use { session ->
            session.events.startStream(UUID.randomUUID(), Started(), ShelfStocked("warm", 1), UserCreated("warm"),
                RoomBooked(UUID.randomUUID(), 9, UUID.randomUUID(), java.time.LocalDate.of(2027, 1, 1), java.time.LocalDate.of(2027, 1, 2)))
            session.saveChanges()
        }
    }
}
