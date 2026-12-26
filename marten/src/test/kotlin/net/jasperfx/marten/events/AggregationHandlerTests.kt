package net.jasperfx.marten.events

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.projections.SingleStreamProjection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** Marten's `User`, as far as these tests read it. */
class AggregationUser(var id: UUID = UUID.randomUUID(), var userName: String = "")

/** Marten's `UserStarted` and `UserUpdated`. */
class UserStarted(var userId: UUID = UUID(0L, 0L))
class UserUpdated(var userId: UUID = UUID(0L, 0L))

/**
 * Marten's `AllSync` as Marten has it: a projection class with conventional methods, whose evolver the KSP processor
 * generates. (`AllSync` in `InlineSnapshotTests.kt` is the same logic as an explicit `evolve`.)
 */
class ConventionalAllSync : SingleStreamProjection<MyAggregate, UUID, Any>() {
    fun create(event: CreateEvent): MyAggregate = MyAggregate().also {
        it.aCount = event.a; it.bCount = event.b; it.cCount = event.c; it.dCount = event.d
    }

    @Suppress("UNUSED_PARAMETER") fun apply(event: AEvent, aggregate: MyAggregate) { aggregate.aCount++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(event: BEvent, aggregate: MyAggregate): MyAggregate = MyAggregate().also {
        it.aCount = aggregate.aCount; it.bCount = aggregate.bCount + 1; it.cCount = aggregate.cCount; it.dCount = aggregate.dCount; it.id = aggregate.id
    }

    @Suppress("UNUSED_PARAMETER") fun apply(aggregate: MyAggregate, event: CEvent) { aggregate.cCount++ }

    @Suppress("UNUSED_PARAMETER")
    fun apply(aggregate: MyAggregate, event: DEvent): MyAggregate = MyAggregate().also {
        it.aCount = aggregate.aCount; it.bCount = aggregate.bCount; it.cCount = aggregate.cCount; it.dCount = aggregate.dCount + 1; it.id = aggregate.id
    }
}

/** Marten's `AsyncEverything`: an asynchronous `Create` and `Apply` that read through the session. */
class AsyncEverything : SingleStreamProjection<MyAggregate, UUID, Any>() {
    @Suppress("RedundantSuspendModifier")
    suspend fun create(event: UserStarted, session: ProjectionSession): MyAggregate {
        val user = session.load(AggregationUser::class.java, event.userId)
        return MyAggregate().also { it.created = user.userName }
    }

    @Suppress("RedundantSuspendModifier")
    suspend fun apply(event: UserUpdated, aggregate: MyAggregate, session: ProjectionSession) {
        val user = session.load(AggregationUser::class.java, event.userId)
        aggregate.updatedBy = user.userName
    }

    @Suppress("UNUSED_PARAMETER") fun apply(event: AEvent, aggregate: MyAggregate) { aggregate.aCount++ }
}

/** Marten's `AsyncCreateSyncApply`. */
class AsyncCreateSyncApply : SingleStreamProjection<MyAggregate, UUID, Any>() {
    @Suppress("RedundantSuspendModifier")
    suspend fun create(event: UserStarted, session: ProjectionSession): MyAggregate {
        val user = session.load(AggregationUser::class.java, event.userId)
        return MyAggregate().also { it.created = user.userName }
    }

    @Suppress("UNUSED_PARAMETER") fun apply(event: AEvent, aggregate: MyAggregate) { aggregate.aCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(event: BEvent, aggregate: MyAggregate) { aggregate.bCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(aggregate: MyAggregate, event: CEvent) { aggregate.cCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(aggregate: MyAggregate, event: DEvent) { aggregate.dCount++ }
}

/** Marten's `SyncCreateAsyncApply`; its asynchronous `Apply` returns a `CompletionStage`, the form Java has. */
class SyncCreateAsyncApply : SingleStreamProjection<MyAggregate, UUID, Any>() {
    fun create(event: CreateEvent): MyAggregate = MyAggregate().also {
        it.aCount = event.a; it.bCount = event.b; it.cCount = event.c; it.dCount = event.d
    }

    fun apply(event: UserUpdated, aggregate: MyAggregate, session: ProjectionSession): CompletionStage<Void?> =
        CompletableFuture.supplyAsync { session.load(AggregationUser::class.java, event.userId) }
            .thenAccept { user -> aggregate.updatedBy = user.userName }

    @Suppress("UNUSED_PARAMETER") fun apply(event: AEvent, aggregate: MyAggregate) { aggregate.aCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(event: BEvent, aggregate: MyAggregate) { aggregate.bCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(aggregate: MyAggregate, event: CEvent) { aggregate.cCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(aggregate: MyAggregate, event: DEvent) { aggregate.dCount++ }
}

/** Marten's `UsingMetadata`: `Create` takes the event and its wrapper, `Apply` the wrapper of its event. */
class UsingMetadata : SingleStreamProjection<MyAggregate, UUID, Any>() {
    fun create(create: CreateEvent, e: EventEnvelope<*>): MyAggregate = MyAggregate().also {
        it.aCount = create.a; it.bCount = create.b; it.cCount = create.c; it.dCount = create.d
        it.id = e.streamId()
    }

    fun apply(event: EventEnvelope<AEvent>, aggregate: MyAggregate) {
        aggregate.eventId = event.id()
        aggregate.aCount++
    }
}

/**
 * The form a Java caller has for an asynchronous projection: `evolveAsync` on the projection, handed the wrapper
 * and the session, completing later on another thread.
 */
class EvolveAsyncProjection : SingleStreamProjection<MyAggregate, UUID, Any>() {
    override fun evolveAsync(snapshot: MyAggregate?, id: UUID, session: ProjectionSession, event: EventEnvelope<out Any>): CompletionStage<MyAggregate?> {
        val data = event.data()
        if (data is UserStarted) {
            return CompletableFuture.supplyAsync {
                MyAggregate().also { it.created = session.load(AggregationUser::class.java, data.userId).userName; it.eventId = event.id() }
            }
        }
        if (data is Finished) return CompletableFuture.completedFuture(null)
        if (data is EEvent) return CompletableFuture.failedFuture(IllegalStateException("an E event cannot be applied"))
        if (data is AEvent) snapshot?.let { it.aCount++ }
        return CompletableFuture.completedFuture(snapshot)
    }
}

/** A handler that throws, in a `suspend` function. */
class ThrowingHandlers : SingleStreamProjection<MyAggregate, UUID, Any>() {
    @Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier")
    suspend fun create(event: CreateEvent): MyAggregate = throw IllegalArgumentException("no aggregate from this event")
}

/** Marten's `ExplicitCounter`'s aggregate: its version is an `int`, Marten's `IRevisioned`. */
class CountedAggregate {
    var version: Int = 0
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
    var bCount: Int = 0
    var cCount: Int = 0
    var dCount: Int = 0
    var eCount: Int = 0
}

/** Marten's `ExplicitCounter`: explicit code for a live aggregation. */
class ExplicitCounter : SingleStreamProjection<CountedAggregate, UUID, Any>() {
    override fun evolve(snapshot: CountedAggregate?, id: UUID, event: EventEnvelope<out Any>): CountedAggregate {
        val aggregate = snapshot ?: CountedAggregate()
        when (event.data()) {
            is AEvent -> aggregate.aCount++
            is BEvent -> aggregate.bCount++
            is CEvent -> aggregate.cCount++
            is DEvent -> aggregate.dCount++
        }
        // the new value is returned whatever happened
        return aggregate
    }
}

/** Marten's `CountedAsString`. */
class CountedAsString {
    var version: Long = 0
    var id: String = ""
    var aCount: Int = 0
    var bCount: Int = 0
    var cCount: Int = 0
    var dCount: Int = 0
    var eCount: Int = 0
}

/** Marten's `ExplicitCounterThatHasStringId`. */
class ExplicitCounterThatHasStringId : SingleStreamProjection<CountedAsString, String, Any>() {
    override fun evolve(snapshot: CountedAsString?, id: String, event: EventEnvelope<out Any>): CountedAsString {
        val aggregate = snapshot ?: CountedAsString()
        when (event.data()) {
            is AEvent -> aggregate.aCount++
            is BEvent -> aggregate.bCount++
            is CEvent -> aggregate.cCount++
            is DEvent -> aggregate.dCount++
        }
        return aggregate
    }
}

/** Marten's `MyCustomGuidId` and `MyCustomStringId`: strong-typed ids. */
data class MyCustomGuidId(val value: UUID)
data class MyCustomStringId(val value: String)

/** Marten's `MyCustomGuidAggregate`. */
class MyCustomGuidAggregate {
    var id: MyCustomGuidId? = null
    var a: Int = 0
    var b: Int = 0
    var c: Int = 0
    var d: Int = 0
}

/** Marten's `MyCustomGuidProjection`: explicit code that is handed the strong-typed id. */
class MyCustomGuidProjection : SingleStreamProjection<MyCustomGuidAggregate, MyCustomGuidId, Any>() {
    var lastId: MyCustomGuidId? = null

    override fun evolve(snapshot: MyCustomGuidAggregate?, id: MyCustomGuidId, event: EventEnvelope<out Any>): MyCustomGuidAggregate {
        lastId = id
        val aggregate = snapshot ?: MyCustomGuidAggregate()
        when (event.data()) {
            is AEvent -> aggregate.a++
            is BEvent -> aggregate.b++
            is CEvent -> aggregate.c++
            is DEvent -> aggregate.d++
        }
        return aggregate
    }
}

/** Marten's `MyCustomStringAggregate`. */
class MyCustomStringAggregate {
    var id: MyCustomStringId? = null
    var a: Int = 0
    var b: Int = 0
    var c: Int = 0
    var d: Int = 0
}

/** Marten's `MyCustomStreamProjection`. */
class MyCustomStreamProjection : SingleStreamProjection<MyCustomStringAggregate, MyCustomStringId, Any>() {
    override fun evolve(snapshot: MyCustomStringAggregate?, id: MyCustomStringId, event: EventEnvelope<out Any>): MyCustomStringAggregate {
        val aggregate = snapshot ?: MyCustomStringAggregate()
        when (event.data()) {
            is AEvent -> aggregate.a++
            is BEvent -> aggregate.b++
            is CEvent -> aggregate.c++
            is DEvent -> aggregate.d++
        }
        return aggregate
    }
}

/** Marten's `Item`: its last two members come from the metadata of the last event. */
class Item {
    var id: UUID = UUID(0L, 0L)
    var description: String = ""
    var started: Boolean = false
    var completed: Boolean = false
    var lastModifiedBy: String? = null
    var lastModified: Instant? = null
    var version: Long = 0
}

class ItemStarted(var description: String = "")
class ItemWorked
class ItemFinished

/**
 * Marten's `ItemProjection`. There the events are applied by conventional methods and the metadata by an override
 * of `ApplyMetadata(aggregate, lastEvent)`; a JVM projection has `evolve` alone, which is handed every event in its
 * wrapper, so the last event's metadata is what the aggregate ends with.
 */
class ItemProjection : SingleStreamProjection<Item, UUID, Any>() {
    override fun evolve(snapshot: Item?, id: UUID, event: EventEnvelope<out Any>): Item {
        val item = snapshot ?: Item()
        when (val data = event.data()) {
            is ItemStarted -> { item.started = true; item.description = data.description }
            is ItemFinished -> item.completed = true
        }
        item.lastModified = event.timestamp()
        item.lastModifiedBy = event.header("last-modified-by")?.toString() ?: "System"
        return item
    }
}

/** Marten's `ItemRecord`: an immutable aggregate. The store writes the id and the version, so those two are settable. */
data class ItemRecord(
    var id: UUID = UUID(0L, 0L),
    val description: String = "",
    val started: Boolean = false,
    val completed: Boolean = false,
    val lastModifiedBy: String = "",
    val lastModified: Instant? = null,
    var version: Int = 0,
)

/** Marten's `ItemRecordProjection`. */
class ItemRecordProjection : SingleStreamProjection<ItemRecord, UUID, Any>() {
    override fun evolve(snapshot: ItemRecord?, id: UUID, event: EventEnvelope<out Any>): ItemRecord? {
        val item = when (val data = event.data()) {
            is ItemStarted -> ItemRecord(description = data.description, started = true)
            is ItemFinished -> snapshot?.copy(completed = true)
            else -> snapshot
        } ?: return null
        return item.copy(lastModified = event.timestamp(), lastModifiedBy = event.header("last-modified-by")?.toString() ?: "System")
    }
}

/** Marten's `aggregate_stream_samples` events and aggregate. */
class InvoicePerson(var name: String = "", var address: String = "") {
    override fun equals(other: Any?): Boolean = other is InvoicePerson && other.name == name && other.address == address
    override fun hashCode(): Int = name.hashCode() * 31 + address.hashCode()
}

enum class InvoiceSendMethod { Email, Post }
enum class InvoiceStatus { Initiated, Issued, Sent }

class InvoiceInitiated(
    var invoiceId: UUID = UUID(0L, 0L), var amount: Double = 0.0, var number: String = "",
    var issuedTo: InvoicePerson = InvoicePerson(), var initiatedAt: Instant = Instant.EPOCH,
)
class InvoiceIssued(var invoiceId: UUID = UUID(0L, 0L), var issuedBy: String = "", var issuedAt: Instant = Instant.EPOCH)
class InvoiceSent(var invoiceId: UUID = UUID(0L, 0L), var sentVia: InvoiceSendMethod = InvoiceSendMethod.Email, var sentAt: Instant = Instant.EPOCH)

/** Marten's `Invoice` (`aggregate_stream_samples`): its members are set by its own `apply` methods only. */
class SampleInvoice {
    var id: UUID = UUID(0L, 0L); private set
    var amount: Double = 0.0; private set
    var number: String = ""; private set
    var status: InvoiceStatus = InvoiceStatus.Initiated; private set
    var issuedTo: InvoicePerson? = null; private set
    var initiatedAt: Instant? = null; private set
    var issuedBy: String? = null; private set
    var issuedAt: Instant? = null; private set
    var sentVia: InvoiceSendMethod = InvoiceSendMethod.Email; private set
    var sentAt: Instant? = null; private set

    fun apply(event: InvoiceInitiated) {
        id = event.invoiceId; amount = event.amount; number = event.number; issuedTo = event.issuedTo
        initiatedAt = event.initiatedAt; status = InvoiceStatus.Initiated
    }

    fun apply(event: InvoiceIssued) { issuedBy = event.issuedBy; issuedAt = event.issuedAt; status = InvoiceStatus.Issued }
    fun apply(event: InvoiceSent) { sentVia = event.sentVia; sentAt = event.sentAt; status = InvoiceStatus.Sent }
}

/**
 * Handlers that are asynchronous, that read through the session and that take the event in its wrapper, and
 * explicit code for an aggregation (#46), in the schema `events_aggregation_handlers`. Marten 10.7.0's tests, by name:
 *
 * - `EventSourcingTests/Aggregation/when_doing_live_aggregations.cs`: the seven facts that fold events through a
 *   projection (the two on a version bound are in `LiveAggregationTests`). Marten folds events held in memory
 *   through the projection's aggregator, with the test's session; here the projection is registered `LIVE`, the
 *   events are a stream of the store, and `aggregateStream` folds them, so the session a handler is handed is the
 *   one the store hands over.
 * - `EventSourcingTests/Projections/using_explicit_code_for_live_aggregation.cs`: its four facts.
 * - `EventSourcingTests/Aggregation/explicit_code_for_aggregation_logic.cs`: `use_strong_typed_guid_based_identifier`
 *   and `use_strong_typed_string_based_identifier`. Its two `use_inline_*` facts are a multi-stream projection
 *   (#29's model), and the five on `StartAndStopProjection` decide by `DetermineAction` with
 *   `ActionType.StoreThenSoftDelete` and `UnDeleteAndStore`, which an `evolve` cannot say.
 * - `EventSourcingTests/Aggregation/using_apply_metadata.cs`: `apply_metadata`, `apply_metadata_on_record`, and the
 *   `Live` and `Inline` rows of `use_with_fetch_for_writing` and `use_with_fetch_for_writing_for_specific_version`
 *   (`use_with_fetch_latest` is in `FetchLatestTests.kt`, the `Async` rows `daemon-core`'s). Marten's tests set the
 *   `Rich` append mode for the version in the snapshot's JSON; the JVM has no rich append, and the version these
 *   tests read is the one a load and a fetch give, which is the stream's.
 * - `EventSourcingTests/Aggregation/aggregate_stream_samples.cs`: its one fact.
 *
 * **An asynchronous handler is run to its end before the next event is applied,** on the calling thread, whether
 * it is a `suspend` function, returns a `CompletionStage` or is a projection's `evolveAsync`; what it throws comes
 * out of the call as it was thrown.
 */
class AggregationHandlerTests : OneOffConfigurationsContext("events_aggregation_handlers") {
    private fun usingDefinition(projection: SingleStreamProjection<*, *, *>, lifecycle: ProjectionLifecycle = ProjectionLifecycle.LIVE) {
        storeOptions { it.projections { p -> p.add(projection, lifecycle) } }
    }

    /** Marten's `LiveAggregation(x => …)`: the events as a stream, folded by the registered projection. */
    private fun liveAggregation(vararg events: Any): MyAggregate? {
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, *events)
        session.saveChanges()
        return session.events.aggregateStream<MyAggregate>(streamId)
    }

    private fun users(vararg names: String): List<AggregationUser> {
        val users = names.map { AggregationUser(userName = it) }
        session.store(*users.toTypedArray())
        session.saveChanges()
        return users
    }

    // =========== Marten: Aggregation/when_doing_live_aggregations.cs

    @Test
    fun sync_apply_and_default_create() {
        usingDefinition(ConventionalAllSync())
        val aggregate = liveAggregation(BEvent(), CEvent(), BEvent(), CEvent(), CEvent(), AEvent(), DEvent())!!

        assertEquals(1, aggregate.aCount)
        assertEquals(2, aggregate.bCount)
        assertEquals(3, aggregate.cCount)
        assertEquals(1, aggregate.dCount)
    }

    @Test
    fun sync_apply_and_specific_create() {
        usingDefinition(ConventionalAllSync())
        val aggregate = liveAggregation(CreateEvent(2, 3, 4, 5), BEvent(), CEvent(), BEvent(), CEvent(), CEvent(), AEvent(), DEvent())!!

        assertEquals(3, aggregate.aCount)
        assertEquals(5, aggregate.bCount)
        assertEquals(7, aggregate.cCount)
        assertEquals(6, aggregate.dCount)
    }

    @Test
    fun async_create_and_apply_with_session() {
        usingDefinition(AsyncEverything())
        val (user1, user2) = users("Creator", "Updater")

        val aggregate = liveAggregation(UserStarted(user1.id), UserUpdated(user2.id))!!

        assertEquals(user1.userName, aggregate.created)
        assertEquals(user2.userName, aggregate.updatedBy)
    }

    @Test
    fun using_sync_value_task_with_otherwise_async_create() {
        usingDefinition(AsyncEverything())
        users("Creator", "Updater")

        val aggregate = liveAggregation(AEvent(), AEvent(), AEvent())!!

        assertEquals(3, aggregate.aCount)
    }

    @Test
    fun async_create_and_sync_apply() {
        usingDefinition(AsyncCreateSyncApply())
        val (user1) = users("Creator")

        val aggregate = liveAggregation(UserStarted(user1.id), BEvent(), CEvent(), BEvent(), CEvent(), CEvent(), AEvent(), DEvent())!!

        assertEquals(user1.userName, aggregate.created)
        assertEquals(1, aggregate.aCount)
        assertEquals(2, aggregate.bCount)
        assertEquals(3, aggregate.cCount)
        assertEquals(1, aggregate.dCount)
    }

    @Test
    fun sync_create_and_async_apply() {
        usingDefinition(SyncCreateAsyncApply())
        val (user1) = users("Updater")

        val aggregate = liveAggregation(
            CreateEvent(2, 3, 4, 5), UserUpdated(user1.id), BEvent(), CEvent(), BEvent(), CEvent(), CEvent(), AEvent(), DEvent(),
        )!!

        assertEquals(user1.userName, aggregate.updatedBy)
        assertEquals(3, aggregate.aCount)
        assertEquals(5, aggregate.bCount)
        assertEquals(7, aggregate.cCount)
        assertEquals(6, aggregate.dCount)
    }

    @Test
    fun using_event_metadata() {
        usingDefinition(UsingMetadata())
        val streamId = UUID.randomUUID()
        val aId = UUID.randomUUID()
        val a = session.events.buildEvent(AEvent()).also { it.id(aId) }
        session.events.startStream(streamId, CreateEvent(2, 3, 4, 5), a)
        session.saveChanges()

        val aggregate = session.events.aggregateStream<MyAggregate>(streamId)!!

        assertEquals(streamId, aggregate.id)
        assertEquals(aId, aggregate.eventId)
    }

    // =========== Marten: Projections/using_explicit_code_for_live_aggregation.cs

    @Test
    fun using_a_custom_projection_for_live_aggregation() {
        usingDefinition(ExplicitCounter())
        val streamId = session.events.startNewStream(SimpleAggregate::class.java, AEvent(), AEvent(), BEvent(), CEvent(), CEvent(), CEvent()).id()
        session.saveChanges()

        val aggregate = session.events.aggregateStream<SimpleAggregate>(streamId)!!
        assertEquals(2, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
        assertEquals(3, aggregate.cCount)
        assertEquals(streamId, aggregate.id)

        // and the aggregate of the explicit code itself, which Marten's test never asks for
        val counted = session.events.aggregateStream<CountedAggregate>(streamId)!!
        assertEquals(2, counted.aCount)
        assertEquals(1, counted.bCount)
        assertEquals(3, counted.cCount)
        assertEquals(streamId, counted.id)
        assertEquals(6, counted.version)
    }

    @Test
    fun using_a_custom_projection_for_live_aggregation_that_has_string_as_id() {
        storeOptions {
            it.projections { p -> p.add(ExplicitCounterThatHasStringId(), ProjectionLifecycle.LIVE) }
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) }
        }
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(CountedAsString::class.java, streamId, AEvent(), AEvent(), BEvent(), CEvent(), CEvent(), CEvent())
        session.saveChanges()

        val aggregate = session.events.aggregateStream<CountedAsString>(streamId)!!
        assertEquals(2, aggregate.aCount)
        assertEquals(1, aggregate.bCount)
        assertEquals(3, aggregate.cCount)
        assertEquals(streamId, aggregate.id)
    }

    @Test
    fun using_a_custom_projection_for_live_aggregation_with_query_session() {
        usingDefinition(ExplicitCounter())
        val streamId = session.events.startNewStream(SimpleAggregate::class.java, AEvent(), AEvent(), BEvent(), CEvent(), CEvent(), CEvent()).id()
        session.saveChanges()

        store.querySession().use { query ->
            val aggregate = query.events.aggregateStream<SimpleAggregate>(streamId)!!
            assertEquals(2, aggregate.aCount)
            assertEquals(1, aggregate.bCount)
            assertEquals(3, aggregate.cCount)
            assertEquals(streamId, aggregate.id)
        }
    }

    @Test
    fun does_not_create_tables() {
        usingDefinition(ExplicitCounter())
        val streamId = session.events.startNewStream(CountedAggregate::class.java, AEvent(), AEvent(), BEvent(), CEvent(), CEvent(), CEvent()).id()
        session.saveChanges()
        store.storage.applyAllConfiguredChangesToDatabase()

        val stream = session.events.fetchForWriting(CountedAggregate::class.java, streamId)
        assertEquals(2, stream.aggregate()!!.aCount)

        val tables = dataSource().connection.use { connection ->
            connection.prepareStatement("select table_name from information_schema.tables where table_schema = ?").use {
                it.setString(1, schemaName)
                it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }
        assertTrue(tables.contains("mt_events"), tables.toString())
        assertFalse(tables.any { it.contains("countedaggregate", ignoreCase = true) }, tables.toString())
    }

    // =========== Marten: Aggregation/explicit_code_for_aggregation_logic.cs

    @Test
    fun use_strong_typed_guid_based_identifier() {
        val projection = MyCustomGuidProjection()
        usingDefinition(projection, ProjectionLifecycle.INLINE)
        assertEquals("id", store.options.documentMappings.single { it.documentType == MyCustomGuidAggregate::class.java }.idMember)

        val streamId = UUID.randomUUID()
        session.events.startStream(MyCustomGuidAggregate::class.java, streamId, AEvent(), BEvent(), BEvent())
        session.saveChanges()

        val aggregate = session.load(MyCustomGuidAggregate::class.java, MyCustomGuidId(streamId))!!
        assertEquals(1, aggregate.a)
        assertEquals(2, aggregate.b)
        assertEquals(0, aggregate.c)
        // the explicit code was handed the strong-typed id, Marten's TId
        assertEquals(MyCustomGuidId(streamId), projection.lastId)
        // and live
        assertEquals(MyCustomGuidId(streamId), session.events.aggregateStream<MyCustomGuidAggregate>(streamId)!!.id)
        assertEquals(MyCustomGuidId(streamId), projection.lastId)
    }

    @Test
    fun use_strong_typed_string_based_identifier() {
        storeOptions {
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) }
            it.projections { p -> p.add(MyCustomStreamProjection(), ProjectionLifecycle.INLINE) }
        }
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(MyCustomStringAggregate::class.java, streamId, AEvent(), BEvent(), BEvent())
        session.saveChanges()

        val aggregate = session.load(MyCustomStringAggregate::class.java, MyCustomStringId(streamId))!!
        assertEquals(1, aggregate.a)
        assertEquals(2, aggregate.b)
        assertEquals(0, aggregate.c)
    }

    // =========== Marten: Aggregation/using_apply_metadata.cs

    private fun itemStore(projection: SingleStreamProjection<*, *, *>, lifecycle: ProjectionLifecycle) {
        storeOptions {
            it.projections { p -> p.add(projection, lifecycle) }
            // the header is on the events only when the store keeps headers
            it.events { e -> e.headersEnabled(true) }
        }
    }

    private fun aStartedAndFinishedItem(type: Class<*>): UUID {
        // a header set on the session is on every event the session captures
        session.setHeader("last-modified-by", "Glenn Frey")
        val id = session.events.startNewStream(type, ItemStarted("Blue item")).id()
        session.saveChanges()
        session.events.append(id, ItemWorked(), ItemWorked(), ItemFinished())
        session.saveChanges()
        return id
    }

    @Test
    fun apply_metadata() {
        itemStore(ItemProjection(), ProjectionLifecycle.INLINE)
        val id = aStartedAndFinishedItem(Item::class.java)

        val item = session.load(Item::class.java, id)!!
        assertEquals("Glenn Frey", item.lastModifiedBy)
        assertEquals(4L, item.version)
        assertTrue(item.completed)
        assertNotNull(item.lastModified)
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun use_with_fetch_for_writing(lifecycle: ProjectionLifecycle) {
        itemStore(ItemProjection(), lifecycle)
        val id = aStartedAndFinishedItem(Item::class.java)

        val item = session.events.fetchForWriting(Item::class.java, id)
        assertEquals("Glenn Frey", item.aggregate()!!.lastModifiedBy)
        assertEquals(4L, item.aggregate()!!.version)
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun use_with_fetch_for_writing_for_specific_version(lifecycle: ProjectionLifecycle) {
        itemStore(ItemProjection(), lifecycle)
        val id = aStartedAndFinishedItem(Item::class.java)

        val item = session.events.fetchForWriting(Item::class.java, id, 4)
        assertEquals("Glenn Frey", item.aggregate()!!.lastModifiedBy)
        assertEquals(4L, item.aggregate()!!.version)
    }

    @Test
    fun apply_metadata_on_record() {
        itemStore(ItemRecordProjection(), ProjectionLifecycle.INLINE)
        val id = aStartedAndFinishedItem(ItemRecord::class.java)

        val item = session.load(ItemRecord::class.java, id)!!
        assertEquals("Glenn Frey", item.lastModifiedBy)
        assertEquals(4, item.version)
        assertEquals(id, item.id)
        assertTrue(item.completed)
    }

    // =========== Marten: Aggregation/aggregate_stream_samples.cs

    @Test
    fun AggregationWithWhenShouldGetTheCurrentState() {
        val invoiceId = UUID.randomUUID()
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val invoiceInitiated = InvoiceInitiated(invoiceId, 34.12, "INV/2021/11/01", InvoicePerson("Oscar the Grouch", "123 Sesame Street"), now)
        val invoiceIssued = InvoiceIssued(invoiceId, "Cookie Monster", now)
        val invoiceSent = InvoiceSent(invoiceId, InvoiceSendMethod.Email, now)

        session.events.append(invoiceId, invoiceInitiated, invoiceIssued, invoiceSent)
        session.saveChanges()

        val invoice = session.events.aggregateStream<SampleInvoice>(invoiceId)

        assertNotNull(invoice)
        assertEquals(invoiceInitiated.invoiceId, invoice!!.id)
        assertEquals(invoiceInitiated.amount, invoice.amount)
        assertEquals(invoiceInitiated.number, invoice.number)
        assertEquals(InvoiceStatus.Sent, invoice.status)
        assertEquals(invoiceInitiated.issuedTo, invoice.issuedTo)
        assertEquals(invoiceInitiated.initiatedAt, invoice.initiatedAt)
        assertEquals(invoiceIssued.issuedBy, invoice.issuedBy)
        assertEquals(invoiceIssued.issuedAt, invoice.issuedAt)
        assertEquals(invoiceSent.sentVia, invoice.sentVia)
        assertEquals(invoiceSent.sentAt, invoice.sentAt)
    }

    // =========== The JVM's own

    /**
     * What the JVM has in place of .NET's discovery at startup (the lead's answer on #46): an aggregate nobody
     * registered is aggregated through its generated evolver at its first use, and the store's list of aggregate
     * types holds the registrations and nothing else, before and after.
     */
    @Test
    fun an_unregistered_aggregate_is_aggregated_at_its_first_use_and_is_never_in_the_stores_list_of_aggregate_types() {
        storeOptions { it.projections { p -> p.add(ExplicitCounter(), ProjectionLifecycle.LIVE) } }
        assertEquals(listOf<Class<*>>(CountedAggregate::class.java), store.options.projections.aggregateTypes.toList())

        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, InvoiceInitiated(streamId, 12.5, "INV/1"), InvoiceIssued(streamId, "somebody"))
        session.saveChanges()
        assertEquals(InvoiceStatus.Issued, session.events.aggregateStream<SampleInvoice>(streamId)!!.status)

        assertEquals(listOf<Class<*>>(CountedAggregate::class.java), store.options.projections.aggregateTypes.toList())
    }

    @Test
    fun a_projections_evolve_async_is_run_to_its_end_for_each_event_live_and_inline() {
        usingDefinition(EvolveAsyncProjection(), ProjectionLifecycle.INLINE)
        val (user) = users("Creator")
        val streamId = UUID.randomUUID()
        val started = session.events.buildEvent(UserStarted(user.id))
        session.events.startStream(streamId, started, AEvent(), AEvent())
        session.saveChanges()

        // inline: the snapshot was written by the save, by a handler that completed on another thread
        val stored = session.load(MyAggregate::class.java, streamId)!!
        assertEquals("Creator", stored.created)
        assertEquals(2, stored.aCount)
        assertEquals(started.id(), stored.eventId)
        assertEquals(3L, stored.version)

        // live, within bounds, onto a state and to the last known aggregate
        assertEquals(1, session.events.aggregateStream<MyAggregate>(streamId, 2)!!.aCount)
        val state = MyAggregate().also { it.aCount = 10 }
        assertSame(state, session.events.aggregateStream<MyAggregate>(streamId, state = state, fromVersion = 2))
        assertEquals(12, state.aCount)

        session.events.append(streamId, Finished())
        session.saveChanges()
        assertNull(session.load(MyAggregate::class.java, streamId))
        assertNull(session.events.aggregateStream<MyAggregate>(streamId))
        assertEquals(2, session.events.aggregateStreamToLastKnown<MyAggregate>(streamId)!!.aCount)
    }

    @Test
    fun what_an_asynchronous_handler_throws_comes_out_as_it_was_thrown() {
        usingDefinition(EvolveAsyncProjection())
        val (user) = users("Creator")
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, UserStarted(user.id), EEvent())
        session.saveChanges()

        val failed = assertThrows(IllegalStateException::class.java) { session.events.aggregateStream<MyAggregate>(streamId) }
        assertEquals("an E event cannot be applied", failed.message)
        // the session is usable afterwards
        assertNotNull(session.events.aggregateStream<MyAggregate>(streamId, 1))
    }

    @Test
    fun what_a_suspend_handler_throws_comes_out_as_it_was_thrown_and_an_inline_save_writes_nothing() {
        usingDefinition(ThrowingHandlers(), ProjectionLifecycle.INLINE)
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, CreateEvent(1, 1, 1, 1))

        val failed = assertThrows(IllegalArgumentException::class.java) { session.saveChanges() }
        assertEquals("no aggregate from this event", failed.message)

        store.querySession().use { query ->
            assertTrue(query.events.fetchStream(streamId).isEmpty())
            assertNull(query.load(MyAggregate::class.java, streamId))
        }
    }

    @Test
    fun a_handler_reads_through_the_session_it_runs_in() {
        usingDefinition(AsyncEverything())
        // the user is stored by this session and not saved: an identity session holds it, and the handler finds it
        store.identitySession().use { identity ->
            val user = AggregationUser(userName = "Held")
            identity.store(user)
            identity.saveChanges()
            val streamId = UUID.randomUUID()
            identity.events.startStream(streamId, UserStarted(user.id))
            identity.saveChanges()
            user.userName = "Changed in memory"

            val aggregate = identity.events.aggregateStream<MyAggregate>(streamId)!!
            assertEquals("Changed in memory", aggregate.created)
        }
    }
}
