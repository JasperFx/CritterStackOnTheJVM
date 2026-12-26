package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentAlias
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.UseOptimisticConcurrency
import net.jasperfx.marten.Version
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.SessionRequests
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.Identity
import net.jasperfx.projections.Ignore
import net.jasperfx.projections.InvalidProjectionException
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** Marten's `CreateEvent` and `Finished`. */
class CreateEvent(var a: Int = 0, var b: Int = 0, var c: Int = 0, var d: Int = 0)
class Finished

/** Marten's `MyAggregate`: its `version` is the aggregate's version. */
class MyAggregate {
    var version: Long = 0
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
    var bCount: Int = 0
    var cCount: Int = 0
    var dCount: Int = 0
    var eCount: Int = 0
    var created: String? = null
    var updatedBy: String? = null
    var eventId: UUID? = null
}

/** Marten's `AllSync` (and `SampleSingleStream`, `AllGood`: the same methods), as an explicit `evolve`. */
open class AllSync : SingleStreamProjection<MyAggregate, UUID, Any>() {
    override fun evolve(snapshot: MyAggregate?, id: UUID, event: EventEnvelope<out Any>): MyAggregate? {
        val data = event.data()
        if (data is CreateEvent) return MyAggregate().also { it.aCount = data.a; it.bCount = data.b; it.cCount = data.c; it.dCount = data.d }
        val aggregate = snapshot ?: MyAggregate()
        when (data) {
            is AEvent -> aggregate.aCount++
            is BEvent -> aggregate.bCount++
            is CEvent -> aggregate.cCount++
            is DEvent -> aggregate.dCount++
        }
        return aggregate
    }
}

/** Marten's `SometimesDeletes`: `Finished` ends an aggregate that has counted more than ten events. */
class SometimesDeletes : AllSync() {
    override fun evolve(snapshot: MyAggregate?, id: UUID, event: EventEnvelope<out Any>): MyAggregate? {
        if (event.data() is Finished) return snapshot?.takeUnless { it.aCount + it.bCount + it.cCount + it.dCount > 10 }
        return super.evolve(snapshot, id, event)
    }
}

/** Marten's `MyAggregateWithDifferentVersionProperty`: the version member is named by the annotation. */
@Aggregate
class MyAggregateWithDifferentVersionProperty {
    @Version var specialVersion: Long = 0
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0

    fun apply(e: AEvent) { aCount++ }
}

/** Marten's `Bug_6230.VersionedThing`: an `int` member called `version`, with no annotation. */
class Started
class Moved

@Aggregate
class VersionedThing {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var moves: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: Started) {}
    @Suppress("UNUSED_PARAMETER") fun apply(e: Moved) { moves++ }
}

/** Marten's `Bug_3310` events and snapshots: two snapshots over one kind of stream, each of its own event. */
/** A snapshot with no version member at all: neither an annotated one nor one called `version`. */
@Aggregate
class UnversionedThing {
    var id: UUID = UUID(0L, 0L)
    var moves: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: Started) {}
    @Suppress("UNUSED_PARAMETER") fun apply(e: Moved) { moves++ }
}

/** An ordinary document, never a snapshot, that happens to have a number called `version`. */
class CountedNote(var id: UUID = UUID.randomUUID(), var version: Int = 0, var text: String = "")

class LoadTestEvent(var value: UUID = UUID(0L, 0L), var count: Int = 0)
class LoadTestUnrelatedEvent

@Aggregate
@DocumentAlias("load_testing_inline_projection")
class LoadTestInlineProjection {
    @Identity var streamKey: String = ""
    var lastValue: UUID = UUID(0L, 0L)
    var sum: Long = 0
    @Version var version: Long = 0

    fun apply(e: LoadTestEvent) { lastValue = e.value; sum += e.count }
}

@Aggregate
@DocumentAlias("load_testing_unrelated_inline_projection")
class LoadTestUnrelatedInlineProjection {
    @Identity var streamKey: String = ""
    var count: Long = 0
    @Version var version: Long = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: LoadTestUnrelatedEvent) { count++ }
}

/** Marten's `aggregation_projection_validation_rules` aggregates. */
@Aggregate
class GuidIdentifiedAggregate {
    var id: UUID = UUID(0L, 0L)
    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) {}
}

@Aggregate
class StringIdentifiedAggregate {
    var id: String = ""
    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) {}
}

/** A snapshot whose id the store cannot write: its projection builds it with the stream's id. */
class SealedTally(val id: UUID, val count: Int)

class SealedTallyProjection : SingleStreamProjection<SealedTally, UUID, Any>() {
    override fun evolve(snapshot: SealedTally?, id: UUID, event: EventEnvelope<out Any>): SealedTally? =
        if (event.data() is AEvent) SealedTally(id, (snapshot?.count ?: 0) + 1) else snapshot
}

/** A snapshot whose `version` is its own business: `@Ignore` keeps the store's hands off it. */
@Aggregate
class DraftedThing {
    var id: UUID = UUID(0L, 0L)
    @field:Ignore var version: Int = 40
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { count++ }
}

/** A snapshot asked to be stored with optimistic concurrency, which a projection's document cannot be. */
@Aggregate
@UseOptimisticConcurrency
class GuardedThing {
    var id: UUID = UUID(0L, 0L)
    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) {}
}

/**
 * Inline single-stream snapshots (#8): the aggregate of a stream written as a document by the commit that appends
 * its events, through the document storage of its type, with the stream's version as its revision. In the schema
 * `events_inline_snapshots`.
 *
 * Ported from Marten 10.7.0 by name, each under the file it is from; the rest is the JVM's own. Marten's
 * conventional methods on a projection class are an explicit `evolve` here, the path every language has; a
 * self-aggregating type is a Kotlin class whose evolver the KSP processor generated. Where a Marten test asks for
 * the asynchronous lifecycle only to reach the validation, the JVM test registers the projection inline.
 */
class InlineSnapshotTests : OneOffConfigurationsContext("events_inline_snapshots") {
    /** The schema's rows, read apart from this file: see [TestRows]. */
    private val rows = TestRows({ dataSource() }, { schemaName })

    /** `mt_version` and the JSON's `version` of one snapshot row, or null when there is none. */
    private fun snapshotRow(tableName: String, id: Any): List<Any?>? =
        rows.select("mt_version, (data ->> 'version')::bigint", tableName, "where id = ?", id).singleOrNull()

    private fun streamVersion(id: Any): Long? = rows.streamVersion(id)

    private fun columnType(tableName: String, column: String): String? = rows.columnType(tableName, column)

    private fun inline(projection: SingleStreamProjection<*, *, *>): DocumentStore =
        storeOptions { it.projections { p -> p.add(projection, ProjectionLifecycle.INLINE) } }

    private fun snapshotOf(type: Class<*>): DocumentStore =
        storeOptions { it.projections { p -> p.snapshot(type, SnapshotLifecycle.INLINE) } }

    private fun <T : Any> loaded(type: Class<T>, id: Any): T? = store.querySession().use { it.load(type, id) }

    // =========== Marten: EventSourcingTests/Aggregation/setting_version_number_on_aggregate.cs

    @Test
    fun set_on_live_aggregation() {
        storeOptions { it.projections { p -> p.add(AllSync(), ProjectionLifecycle.LIVE) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val aggregate = session.events.aggregateStream(MyAggregate::class.java, streamId)!!
        assertEquals(3L, aggregate.version)
        assertEquals(1, aggregate.aCount)
    }

    @Test
    fun set_on_inline_single_stream_aggregation() {
        inline(AllSync())
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val aggregate = session.load(MyAggregate::class.java, streamId)!!
        assertEquals(3L, aggregate.version)
    }

    @Test
    fun set_version_on_aggregate_with_explicit_Version_attribute() {
        snapshotOf(MyAggregateWithDifferentVersionProperty::class.java)
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, AEvent(), AEvent(), AEvent())
        session.saveChanges()

        val aggregate = session.load(MyAggregateWithDifferentVersionProperty::class.java, streamId)!!
        assertEquals(3L, aggregate.specialVersion)
    }

    // =========== Marten: EventSourcingTests/Aggregation/aggregates_should_be_registered_as_document_mappings_automatically.cs

    @Test
    fun aggregations_are_registered() {
        snapshotOf(VersionedThing::class.java)
        assertTrue(store.options.documentMappings.any { it.documentType == VersionedThing::class.java })
    }

    @Test
    fun aggregate_projections_should_automatically_register_the_aggregate_document_type() {
        inline(AllSync())
        // MyAggregate is the aggregate type of AllSync
        assertTrue(store.options.documentMappings.any { it.documentType == MyAggregate::class.java })
    }

    @Test
    fun inline_aggregations_are_registered() {
        snapshotOf(VersionedThing::class.java)
        assertTrue(store.options.documentMappings.any { it.documentType == VersionedThing::class.java })
        // and its table is part of the store's schema before the first save
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals("bigint", columnType("mt_doc_versionedthing", "mt_version"))
    }

    // =========== Marten: EventSourcingTests/Aggregation/when_doing_inline_per_stream_aggregations_with_Guid_stream_identity.cs

    @Test
    fun explicitly_new_stream() {
        inline(AllSync())
        val stream1 = UUID.randomUUID()
        val stream2 = UUID.randomUUID()
        session.events.startStream(stream1, CreateEvent(1, 2, 3, 4), AEvent(), AEvent(), AEvent())
        session.events.startStream(stream2, CreateEvent(3, 3, 3, 3), AEvent(), BEvent(), CEvent())
        session.saveChanges()

        assertCounts(loaded(MyAggregate::class.java, stream1)!!, 4, 2, 3, 4)
        assertCounts(loaded(MyAggregate::class.java, stream2)!!, 4, 4, 4, 3)
    }

    @Test
    fun new_stream_but_not_marked_that_way() {
        inline(AllSync())
        val stream1 = UUID.randomUUID()
        val stream2 = UUID.randomUUID()
        session.events.append(stream1, CreateEvent(1, 2, 3, 4), AEvent(), AEvent(), AEvent())
        session.events.append(stream2, CreateEvent(3, 3, 3, 3), AEvent(), BEvent(), CEvent())
        session.saveChanges()

        assertCounts(loaded(MyAggregate::class.java, stream1)!!, 4, 2, 3, 4)
        assertCounts(loaded(MyAggregate::class.java, stream2)!!, 4, 4, 4, 3)
    }

    @Test
    fun adding_to_an_existing_stream() {
        inline(AllSync())
        val stream1 = UUID.randomUUID()
        val stream2 = UUID.randomUUID()
        session.store(MyAggregate().also { it.id = stream1; it.aCount = 1; it.bCount = 2; it.cCount = 3; it.dCount = 4 })
        session.store(MyAggregate().also { it.id = stream2; it.aCount = 3; it.bCount = 3; it.cCount = 3; it.dCount = 3 })
        session.saveChanges()

        session.events.append(stream1, AEvent(), AEvent(), AEvent())
        session.events.append(stream2, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        assertCounts(loaded(MyAggregate::class.java, stream1)!!, 4, 2, 3, 4)
        assertCounts(loaded(MyAggregate::class.java, stream2)!!, 4, 4, 4, 3)
    }

    @Test
    fun maybe_delete_negative() {
        inline(SometimesDeletes())
        val stream1 = UUID.randomUUID()
        session.events.startStream(stream1, CreateEvent(1, 1, 1, 1), AEvent(), AEvent(), AEvent(), Finished())
        session.saveChanges()

        assertNotNull(loaded(MyAggregate::class.java, stream1))
    }

    @Test
    fun maybe_delete_positive() {
        inline(SometimesDeletes())
        val stream1 = UUID.randomUUID()
        val events = ArrayList<Any>()
        repeat(18) { events.add(AEvent()) }
        // this trips the finished, maybe-delete logic
        events.add(Finished())
        session.events.startStream(stream1, events)
        session.saveChanges()

        assertNull(loaded(MyAggregate::class.java, stream1))
    }

    private fun assertCounts(aggregate: MyAggregate, a: Int, b: Int, c: Int, d: Int) {
        assertEquals(listOf(a, b, c, d), listOf(aggregate.aCount, aggregate.bCount, aggregate.cCount, aggregate.dCount))
    }

    // =========== Marten: EventSourcingTests/Bugs/Aggregation/Bug_6230_quick_append_inline_snapshot_version.cs
    // The `QuickWithServerTimestamps` row and the `Quick` row; the JVM has no `Rich` mode. Marten's reads of the
    // stream's state, of the latest aggregate and through LINQ are the reads node's: the stream's version is read
    // from mt_streams here.

    @Test
    fun inline_snapshot_version_after_a_plain_append() = inline_snapshot_version_after_a_plain_append(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

    @Test
    fun inline_snapshot_version_after_a_plain_append_under_quick() = inline_snapshot_version_after_a_plain_append(EventAppendMode.QUICK)

    private fun inline_snapshot_version_after_a_plain_append(mode: EventAppendMode) {
        storeOptions { options ->
            options.events { it.appendMode(mode) }
            options.projections { p -> p.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE) }
        }
        val id = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(VersionedThing::class.java, id, Started())
            session.saveChanges()
        }
        assertEquals(1, loaded(VersionedThing::class.java, id)!!.version)

        store.lightweightSession().use { session ->
            session.events.append(id, Moved())
            session.saveChanges()
        }
        val doc = loaded(VersionedThing::class.java, id)!!
        assertEquals(2L, streamVersion(id))
        assertEquals(1, doc.moves)
        assertEquals(2, doc.version)

        store.lightweightSession().use { session ->
            session.events.append(id, Moved(), Moved())
            session.saveChanges()
        }
        val later = loaded(VersionedThing::class.java, id)!!
        assertEquals(3, later.moves)
        assertEquals(4, later.version)
    }

    // =========== Marten: EventSourcingTests/Bugs/Bug_3310_inline_projections_with_quick_append.cs
    // Conjoined tenancy and string keys, as in Marten. The rows that append with an expected version wait for the
    // append node.

    private val tenant = "tenant-1"
    private val iterations = 3
    private val nSize = 10

    private fun bug3310(): DocumentStore = storeOptions {
        it.events { e ->
            e.tenancyStyle(TenancyStyle.CONJOINED).streamIdentity(StreamIdentity.AS_STRING)
                .addEventTypes(listOf(LoadTestEvent::class.java, LoadTestUnrelatedEvent::class.java))
        }
        it.allDocumentsAreMultiTenanted()
        it.projections { p ->
            p.snapshot(LoadTestInlineProjection::class.java, SnapshotLifecycle.INLINE)
            p.snapshot(LoadTestUnrelatedInlineProjection::class.java, SnapshotLifecycle.INLINE)
        }
    }

    private fun newKey(): String = UUID.randomUUID().toString()

    private fun preload(session: net.jasperfx.marten.DocumentSession) {
        session.events.startStream(newKey(), LoadTestEvent(UUID.randomUUID(), 0), LoadTestUnrelatedEvent())
        session.saveChanges()
    }

    private fun sum1ToN(n: Long): Long = n * (n + 1) / 2

    @Test
    fun start_and_append_events_to_same_stream() {
        bug3310().lightweightSession(tenant).use { session ->
            val streamId = newKey()
            session.events.startStream(
                LoadTestInlineProjection::class.java, streamId,
                LoadTestEvent(UUID.randomUUID(), 1), LoadTestEvent(UUID.randomUUID(), 2), LoadTestEvent(UUID.randomUUID(), 3),
            )
            session.saveChanges()

            session.events.append(streamId, LoadTestEvent(UUID.randomUUID(), 4), LoadTestEvent(UUID.randomUUID(), 5))
            session.saveChanges()

            val doc = session.load(LoadTestInlineProjection::class.java, streamId)!!
            assertEquals(5L, doc.version)
        }
    }

    @Test
    fun create_1_stream_with_many_events() {
        bug3310().lightweightSession(tenant).use { session ->
            preload(session)
            repeat(iterations) {
                val key = newKey()
                session.events.startStream(key, (1..nSize).map { LoadTestEvent(UUID.randomUUID(), it) })
                session.saveChanges()
                assertEquals(nSize.toLong(), session.load(LoadTestInlineProjection::class.java, key)!!.version)
            }
        }
    }

    @Test
    fun update_1_stream_with_many_events() {
        bug3310().lightweightSession(tenant).use { session ->
            preload(session)
            val key = newKey()
            var eventCount = 1
            session.events.startStream(key, LoadTestEvent(UUID.randomUUID(), eventCount))
            session.saveChanges()

            repeat(iterations) {
                val events = (eventCount + 1..eventCount + nSize).map { LoadTestEvent(UUID.randomUUID(), it) }
                eventCount += nSize
                session.events.append(key, events)
                session.saveChanges()
            }

            val result = session.load(LoadTestInlineProjection::class.java, key)!!
            // where the bug showed: the snapshot's version is the stream's, not the last event's as the client knew it
            assertEquals(eventCount.toLong(), result.version)
            assertEquals(sum1ToN(eventCount.toLong()), result.sum)
        }
    }

    @Test
    fun create_many_streams_with_1_event() {
        bug3310().lightweightSession(tenant).use { session ->
            preload(session)
            repeat(iterations) {
                val keys = (1..nSize).map { i -> newKey().also { key -> session.events.startStream(key, LoadTestEvent(UUID.randomUUID(), i)) } }
                session.saveChanges()
                assertEquals(1L, session.load(LoadTestInlineProjection::class.java, keys[0])!!.version)
            }
        }
    }

    @Test
    fun update_many_streams_with_1_event() {
        bug3310().lightweightSession(tenant).use { session ->
            preload(session)
            val keys = (1..nSize).map { newKey().also { key -> session.events.startStream(key, LoadTestEvent(UUID.randomUUID(), 0)) } }
            session.saveChanges()

            for (iteration in 1..iterations) {
                for (key in keys) session.events.append(key, LoadTestEvent(UUID.randomUUID(), iteration))
                session.saveChanges()
            }

            val result = session.load(LoadTestInlineProjection::class.java, keys[0])!!
            assertEquals(iterations + 1L, result.version)
            assertEquals(sum1ToN(iterations.toLong()), result.sum)
        }
    }

    // =========== Marten: EventSourcingTests/Aggregation/aggregation_projection_validation_rules.cs

    private fun errorMessageFor(configure: (StoreOptions.Builder) -> Unit): String =
        assertThrows(InvalidProjectionException::class.java) {
            StoreOptions.builder(dataSource()).databaseSchemaName(schemaName).also(configure).build()
        }.message!!

    @Test
    fun aggregate_id_is_wrong_type_1() {
        val message = errorMessageFor {
            it.events { e -> e.streamIdentity(StreamIdentity.AS_GUID) }
            it.projections { p -> p.snapshot(StringIdentifiedAggregate::class.java, SnapshotLifecycle.INLINE) }
        }
        assertTrue(message.contains("Id type mismatch"), message)
    }

    @Test
    fun aggregate_id_is_wrong_type_2() {
        val message = errorMessageFor {
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) }
            it.projections { p -> p.snapshot(GuidIdentifiedAggregate::class.java, SnapshotLifecycle.INLINE) }
        }
        assertTrue(message.contains("Id type mismatch"), message)
    }

    @Test
    fun if_events_are_multi_tenanted_and_global_projections_are_disabled_so_must_the_projected_view() {
        val message = errorMessageFor {
            it.events { e -> e.tenancyStyle(TenancyStyle.CONJOINED) }
            it.projections { p -> p.snapshot(GuidIdentifiedAggregate::class.java, SnapshotLifecycle.INLINE) }
        }
        val expected = "Tenancy storage style mismatch between the events (CONJOINED) and the aggregate type " +
            GuidIdentifiedAggregate::class.java.name + " (SINGLE)"
        assertTrue(message.contains(expected), message)
    }

    @Test
    fun if_the_aggregate_is_multi_tenanted_but_the_events_are_not() {
        val message = errorMessageFor {
            it.projections { p -> p.snapshot(GuidIdentifiedAggregate::class.java, SnapshotLifecycle.INLINE) }
            it.document(GuidIdentifiedAggregate::class.java) { d -> d.multiTenanted() }
        }
        val expected = "Tenancy storage style mismatch between the events (SINGLE) and the aggregate type " +
            GuidIdentifiedAggregate::class.java.name + " (CONJOINED)"
        assertTrue(message.contains(expected), message)
    }

    // =========== the JVM's own

    @Test
    fun a_snapshot_is_a_document_with_numeric_revisions_that_follow_its_stream() {
        snapshotOf(VersionedThing::class.java)
        val mapping = store.options.documentMappings.single { it.documentType == VersionedThing::class.java }
        assertTrue(mapping.useNumericRevisions)
        assertFalse(mapping.useOptimisticConcurrency)

        val id = UUID.randomUUID()
        session.events.startStream(VersionedThing::class.java, id, Started(), Moved())
        session.saveChanges()
        // an int member called version is not a revision member of the mapping: the column stays bigint, as Marten's
        assertEquals("bigint", columnType("mt_doc_versionedthing", "mt_version"))
        assertEquals(listOf<Any?>(2L, 2L), snapshotRow("mt_doc_versionedthing", id))

        // the composite appends the events first, and the snapshot's revision is read from the stream's row
        val composite = sql.statements().last { it.contains("mt_doc_versionedthing") }
        assertTrue(composite.indexOf("mt_quick_append_events") in 0 until composite.indexOf("mt_doc_versionedthing"), composite)
        assertTrue(composite.contains("COALESCE((select version from"), composite)
    }

    @Test
    fun a_plain_append_stores_zero_in_the_json_and_the_streams_version_in_the_column() {
        snapshotOf(VersionedThing::class.java)
        val id = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(VersionedThing::class.java, id, Started()); it.saveChanges() }
        assertEquals(listOf<Any?>(1L, 1L), snapshotRow("mt_doc_versionedthing", id))

        // mt_quick_append_events numbers the events on the server, so the client knows no version to put in the
        // JSON: Marten 10.7.0 writes 0 there too, and a load gives the member the column's value
        store.lightweightSession().use { it.events.append(id, Moved()); it.saveChanges() }
        assertEquals(listOf<Any?>(2L, 0L), snapshotRow("mt_doc_versionedthing", id))
        assertEquals(2, loaded(VersionedThing::class.java, id)!!.version)
    }

    @Test
    fun the_instance_a_save_wrote_holds_the_streams_version_after_the_commit() {
        snapshotOf(VersionedThing::class.java)
        val id = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(VersionedThing::class.java, id, Started()); it.saveChanges() }

        store.identitySession().use { session ->
            session.events.append(id, Moved(), Moved())
            session.saveChanges()
            // the session keeps the aggregate it wrote, with the revision the statement returned
            val held = session.load(VersionedThing::class.java, id)!!
            assertEquals(3, held.version)
            assertEquals(2, held.moves)
            assertSame(held, session.load(VersionedThing::class.java, id))
        }
    }

    @Test
    fun a_snapshot_none_of_whose_events_are_in_the_save_is_not_written() {
        storeOptions {
            it.projections { p ->
                p.snapshot(LoadTestInlineProjection::class.java, SnapshotLifecycle.INLINE)
                p.snapshot(LoadTestUnrelatedInlineProjection::class.java, SnapshotLifecycle.INLINE)
            }
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) }
        }
        val key = newKey()
        session.events.startStream(key, LoadTestEvent(UUID.randomUUID(), 1), LoadTestUnrelatedEvent())
        session.saveChanges()
        assertEquals(2L, snapshotRow("mt_doc_load_testing_inline_projection", key)!![0])
        assertEquals(2L, snapshotRow("mt_doc_load_testing_unrelated_inline_projection", key)!![0])

        sql.clear()
        session.events.append(key, LoadTestEvent(UUID.randomUUID(), 2))
        session.saveChanges()
        // the stream is at 3, and so is the snapshot that took the event; the other one stays where its last write left it
        assertEquals(3L, snapshotRow("mt_doc_load_testing_inline_projection", key)!![0])
        assertEquals(2L, snapshotRow("mt_doc_load_testing_unrelated_inline_projection", key)!![0])
        assertFalse(sql.executedSql().contains("mt_doc_load_testing_unrelated_inline_projection"), sql.executedSql())

        // a stream that holds no event of either gets no snapshot
        val other = newKey()
        session.events.startStream(other, AEvent())
        session.saveChanges()
        assertNull(snapshotRow("mt_doc_load_testing_inline_projection", other))
    }

    @Test
    fun a_snapshot_its_projection_ends_is_deleted_in_the_commit_of_the_event() {
        inline(SometimesDeletes())
        val id = UUID.randomUUID()
        val events = ArrayList<Any>()
        repeat(12) { events.add(AEvent()) }
        session.events.startStream(id, events)
        session.saveChanges()
        assertNotNull(loaded(MyAggregate::class.java, id))

        session.events.append(id, Finished())
        session.saveChanges()
        assertNull(loaded(MyAggregate::class.java, id))
        assertEquals(13L, streamVersion(id))

        // the stream goes on, and a later event builds the snapshot anew, at the stream's version
        session.events.append(id, AEvent())
        session.saveChanges()
        val again = loaded(MyAggregate::class.java, id)!!
        assertEquals(1, again.aCount)
        assertEquals(14L, again.version)
    }

    @Test
    fun a_refused_save_writes_no_snapshot_and_the_next_save_writes_it_once() {
        snapshotOf(VersionedThing::class.java)
        val taken = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(VersionedThing::class.java, taken, Started()); it.saveChanges() }

        val id = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(VersionedThing::class.java, id, Started(), Moved())
            val collision = session.events.startStream(VersionedThing::class.java, taken, Started())
            assertThrows(net.jasperfx.events.ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
            assertNull(snapshotRow("mt_doc_versionedthing", id))
            assertEquals(1, session.pendingChanges.streams().count { it === collision })
            assertTrue(session.pendingChanges.operations().isEmpty(), "the snapshot writes are built anew at the next save")

            session.ejectAllPendingChanges()
            session.events.startStream(VersionedThing::class.java, id, Started(), Moved())
            session.saveChanges()
        }
        assertEquals(listOf<Any?>(2L, 2L), snapshotRow("mt_doc_versionedthing", id))
        assertEquals(1, loaded(VersionedThing::class.java, id)!!.moves)
    }

    @Test
    fun a_snapshot_with_a_read_only_id_is_stored_under_the_id_its_projection_gave_it() {
        inline(SealedTallyProjection())
        val id = UUID.randomUUID()
        session.events.startStream(id, AEvent(), AEvent())
        session.saveChanges()
        session.events.append(id, AEvent())
        session.saveChanges()

        val tally = loaded(SealedTally::class.java, id)!!
        assertEquals(id, tally.id)
        assertEquals(3, tally.count)
        assertEquals(3L, snapshotRow("mt_doc_sealedtally", id)!![0])
    }

    /**
     * The lead's call on the node: JasperFx's rule for the version member (an annotated member first, else an `int`
     * or a `long` called `version`) is a snapshot's. A snapshot type with neither is still a document at its
     * stream's revision; nothing of the stream's version is in its JSON.
     */
    @Test
    fun a_snapshot_type_with_no_version_member_is_stored_at_its_streams_revision() {
        snapshotOf(UnversionedThing::class.java)
        val mapping = store.options.documentMappings.single { it.documentType == UnversionedThing::class.java }
        assertTrue(mapping.useNumericRevisions)

        val id = UUID.randomUUID()
        session.events.startStream(UnversionedThing::class.java, id, Started(), Moved())
        session.saveChanges()
        assertEquals(listOf<Any?>(2L, null), snapshotRow("mt_doc_unversionedthing", id))

        session.events.append(id, Moved())
        session.saveChanges()
        assertEquals(listOf<Any?>(3L, null), snapshotRow("mt_doc_unversionedthing", id))
        assertEquals(2, loaded(UnversionedThing::class.java, id)!!.moves)
        assertEquals(2, session.events.aggregateStream(UnversionedThing::class.java, id)!!.moves)
    }

    /** And the other half: a document that is no snapshot keeps `@Version` as its only rule (#37). */
    @Test
    fun an_ordinary_document_with_a_number_called_version_is_not_versioned_by_it() {
        storeOptions {
            it.registerDocumentType(CountedNote::class.java)
            it.projections { p -> p.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE) }
        }
        val note = CountedNote(version = 7, text = "mine")
        session.store(note)
        session.saveChanges()

        val mapping = store.options.documentMappings.single { it.documentType == CountedNote::class.java }
        assertFalse(mapping.useNumericRevisions, "a member called version makes no revisioned document")
        assertEquals("uuid", columnType("mt_doc_countednote", "mt_version"))
        assertEquals(7, note.version, "the store wrote nothing to the member")
        assertEquals(7, loaded(CountedNote::class.java, note.id)!!.version, "and a load reads it from the document's own JSON")

        // stored again with the same number: no revision check, since it is not one
        session.store(CountedNote(note.id, 7, "again"))
        session.saveChanges()
        assertEquals("again", loaded(CountedNote::class.java, note.id)!!.text)
    }

    /**
     * A snapshot's write reads `mt_streams`. In a schema the store creates as it goes, a snapshot type stored before
     * any event was appended finds the event tables there: the store creates them ahead of the snapshot's own table.
     * Marten 10.7.0 does not, and fails that write (measured, `EventSliceMartenRowsTests`).
     */
    @Test
    fun a_snapshot_type_stored_before_any_event_finds_the_event_tables() {
        snapshotOf(VersionedThing::class.java)
        assertNull(columnType("mt_streams", "version"), "a schema with no event table yet")
        assertNull(columnType("mt_doc_versionedthing", "mt_version"))

        val id = UUID.randomUUID()
        assertNull(loaded(VersionedThing::class.java, id), "a load of a snapshot type before any event")
        assertEquals("bigint", columnType("mt_streams", "version"), "the event tables came with the snapshot's storage")

        session.store(VersionedThing().also { it.id = id })
        session.saveChanges()
        assertEquals(1L, snapshotRow("mt_doc_versionedthing", id)!![0], "no stream of that id: revision 1, as Marten's expression gives it")
        assertNull(streamVersion(id))
    }

    @Test
    fun a_version_member_marked_ignore_is_left_alone() {
        snapshotOf(DraftedThing::class.java)
        val id = UUID.randomUUID()
        session.events.startStream(id, AEvent(), AEvent())
        session.saveChanges()

        assertEquals(listOf<Any?>(2L, 40L), snapshotRow("mt_doc_draftedthing", id))
        assertEquals(40, loaded(DraftedThing::class.java, id)!!.version)
        assertEquals(40, session.events.aggregateStream(DraftedThing::class.java, id)!!.version)
    }

    @Test
    fun the_application_can_store_a_snapshot_itself_and_its_revision_is_still_the_streams() {
        snapshotOf(VersionedThing::class.java)
        val id = UUID.randomUUID()
        session.events.startStream(VersionedThing::class.java, id, Started(), Moved(), Moved())
        session.saveChanges()

        // Marten's statement for a projection's document: revision 0 means "the version of the stream of this id"
        val mine = VersionedThing().also { it.id = id; it.moves = 40 }
        session.store(mine)
        session.saveChanges()
        assertEquals(3L, snapshotRow("mt_doc_versionedthing", id)!![0])
        assertEquals(40, loaded(VersionedThing::class.java, id)!!.moves)

        // and with no stream of that id, the first revision
        val alone = VersionedThing().also { it.id = UUID.randomUUID() }
        session.store(alone)
        session.saveChanges()
        assertEquals(1L, snapshotRow("mt_doc_versionedthing", alone.id)!![0])
    }

    @Test
    fun a_projections_document_cannot_be_stored_with_optimistic_concurrency() {
        // Marten 10.7.0 refuses the same: a projection's document always has numeric revisions
        val annotated = assertThrows(InvalidDocumentException::class.java) {
            StoreOptions.builder(dataSource()).databaseSchemaName(schemaName)
                .projections { p -> p.snapshot(GuardedThing::class.java, SnapshotLifecycle.INLINE) }.build()
        }
        assertTrue(annotated.message!!.contains("is the target document of a projection"), annotated.message)

        val explicit = assertThrows(InvalidDocumentException::class.java) {
            StoreOptions.builder(dataSource()).databaseSchemaName(schemaName)
                .projections { p -> p.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE) }
                .document(VersionedThing::class.java) { d -> d.useOptimisticConcurrency(true) }.build()
        }
        assertTrue(explicit.message!!.contains("is the target document of a projection"), explicit.message)

        // a store policy that asks for it is overruled for the projection's document, as Marten's own policy runs last
        val store = storeOptions {
            it.allDocumentsEnforceOptimisticConcurrency()
            it.projections { p -> p.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE) }
        }
        assertTrue(store.options.documentMappings.single { it.documentType == VersionedThing::class.java }.useNumericRevisions)
    }

    @Test
    fun the_asynchronous_lifecycle_is_refused_until_it_is_built() {
        assertThrows(IllegalArgumentException::class.java) {
            StoreOptions.builder(dataSource()).projections { p -> p.snapshot(VersionedThing::class.java, SnapshotLifecycle.ASYNC) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            StoreOptions.builder(dataSource()).projections { p -> p.add(AllSync(), ProjectionLifecycle.ASYNC) }
        }
    }

    @Test
    fun a_lightweight_session_reads_the_stored_snapshot_and_an_aggregate_it_wrote_is_not_its_documents() {
        snapshotOf(VersionedThing::class.java)
        val id = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(VersionedThing::class.java, id, Started())
            session.saveChanges()
            val first = session.load(VersionedThing::class.java, id)!!
            // a lightweight session keeps no documents: each load reads the row
            assertNotSame(first, session.load(VersionedThing::class.java, id))
            assertEquals(1, SessionRequests.during(session) { session.load(VersionedThing::class.java, id) })
        }
    }
}

/**
 * What a save with an inline snapshot sends, counted on the wire (#8), over ONE connection: a start is the composite
 * and its commit, because a new stream has no snapshot to read; an append reads the stored snapshots of the save's
 * streams in one round trip first.
 */
class InlineSnapshotRoundTripTests : StoreContext<InlineSnapshotRoundTripsFixture>(InlineSnapshotRoundTripsFixture::class.java) {
    @Test
    fun starting_a_stream_with_an_inline_snapshot_is_one_round_trip_and_its_commit() {
        store.lightweightSession().use { session ->
            val id = UUID.randomUUID()
            session.events.startStream(VersionedThing::class.java, id, Started(), Moved())
            WireCounter().use { wire ->
                session.saveChanges()
                assertEquals(2, wire.roundTrips(), "the composite and the COMMIT:\n" + wire.messages().joinToString("\n"))
            }
            assertEquals(1, session.requestCount)
        }
    }

    @Test
    fun appending_reads_the_snapshots_of_the_saves_streams_in_one_round_trip() {
        val ids = (1..5).map { UUID.randomUUID() }
        store.lightweightSession().use { session ->
            for (id in ids) session.events.startStream(VersionedThing::class.java, id, Started())
            assertEquals(2, WireCounter.roundTripsOf { session.saveChanges() })
        }

        store.lightweightSession().use { session ->
            for (id in ids) session.events.append(id, Moved())
            WireCounter().use { wire ->
                session.saveChanges()
                assertEquals(3, wire.roundTrips(), "the snapshots, the composite and the COMMIT:\n" + wire.messages().joinToString("\n"))
            }
            assertEquals(2, session.requestCount)
        }
        store.querySession().use { query -> for (id in ids) assertEquals(2, query.load(VersionedThing::class.java, id)!!.version) }
    }

    @Test
    fun an_identity_session_that_holds_the_snapshot_appends_without_reading_it() {
        val id = UUID.randomUUID()
        store.identitySession().use { session ->
            session.events.startStream(VersionedThing::class.java, id, Started())
            session.saveChanges()
            // the session keeps the documents it writes, the snapshot among them, as Marten's identity-map storage does
            session.events.append(id, Moved())
            assertEquals(2, WireCounter.roundTripsOf { session.saveChanges() })
            assertEquals(2, session.load(VersionedThing::class.java, id)!!.version)
        }
        // a lightweight session keeps nothing: its second save reads the row
        store.lightweightSession().use { session ->
            session.events.append(id, Moved())
            session.saveChanges()
            session.events.append(id, Moved())
            assertEquals(3, WireCounter.roundTripsOf { session.saveChanges() })
        }
        store.querySession().use { query ->
            val thing = query.load(VersionedThing::class.java, id)!!
            assertEquals(3, thing.moves)
            assertEquals(4, thing.version)
        }
    }
}

/** The store of [InlineSnapshotRoundTripTests], over one connection. The schema is dropped and created once per run. */
class InlineSnapshotRoundTripsFixture : StoreFixture("events_snapshot_round_trips") {
    private val connection = SingleConnectionDataSource()

    override fun dataSource(): javax.sql.DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.projections { p -> p.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE) }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        // the store's first use of the events and of the snapshot's table checks their schema, on connections of its own
        store.lightweightSession().use { it.events.startStream(VersionedThing::class.java, UUID.randomUUID(), Started()); it.saveChanges() }
    }
}
