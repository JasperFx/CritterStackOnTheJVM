package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.FetchStyle
import net.jasperfx.marten.compliance.batched
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import javax.sql.DataSource

/**
 * `fetchLatest` on each plan: Marten's `fetch_latest_live_aggregate`, `fetch_latest_inline_aggregate` and
 * `fetch_latest_append_mode_matrix` (#48), by name, under each append mode the JVM has. A test Marten writes once
 * directly and once `_in_batch` runs here once per [FetchStyle].
 */
abstract class FetchLatestTestsBase(schema: String, mode: EventAppendMode, private val inline: Boolean) : AppendModeContext(schema, mode) {
    protected fun guidStore(identityMap: Boolean = true): DocumentStore = storeOptions { options ->
        options.events { it.useIdentityMapForAggregates(identityMap) }
        if (inline) options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) }
    }

    protected fun stringStore(): DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        if (inline) options.projections { it.snapshot(SimpleAggregateAsString::class.java, SnapshotLifecycle.INLINE) }
    }

    private fun sixLetters(): List<Any> = listOf(AEvent(), BEvent(), BEvent(), CEvent(), CEvent(), CEvent())

    private fun letters(a: SimpleAggregate?): List<Int>? = a?.let { listOf(it.aCount, it.bCount, it.cCount, it.dCount) }
    private fun letters(a: SimpleAggregateAsString?): List<Int>? = a?.let { listOf(it.aCount, it.bCount, it.cCount, it.dCount) }

    private inline fun <reified T : Any> DocumentSession.latest(style: FetchStyle, streamId: Any): T? =
        if (style == FetchStyle.DIRECT) events.fetchLatest<T>(streamId) else batched { it.fetchLatest<T>(streamId) }

    // from_no_current_activity_guid_centric[_in_batch]; the matrix's live_ and inline_aggregate_fetches_latest
    @ParameterizedTest
    @EnumSource(FetchStyle::class)
    fun from_no_current_activity_guid_centric(style: FetchStyle) {
        val store = guidStore()
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, sixLetters())
        session.saveChanges()

        store.lightweightSession().use { query ->
            val document = query.latest<SimpleAggregate>(style, streamId)!!
            assertEquals(streamId, document.id)
            assertEquals(6, document.version)
            assertEquals(listOf(1, 2, 3, 0), letters(document))
        }
    }

    // from_no_current_activity_string_centric[_in_batch]; the matrix's ..._with_string_identifier
    @ParameterizedTest
    @EnumSource(FetchStyle::class)
    fun from_no_current_activity_string_centric(style: FetchStyle) {
        val store = stringStore()
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(SimpleAggregateAsString::class.java, streamId, sixLetters())
        session.saveChanges()

        store.lightweightSession().use { query ->
            val document = query.latest<SimpleAggregateAsString>(style, streamId)!!
            assertEquals(streamId, document.id)
            assertEquals(listOf(1, 2, 3, 0), letters(document))
        }
    }

    // from_after_fetch_for_writing_guid_centric_brand_new[_no_optimization | _with_optimization][_in_batch]
    @ParameterizedTest
    @MethodSource("stylesAndMaps")
    fun from_after_fetch_for_writing_guid_centric_brand_new(style: FetchStyle, identityMap: Boolean) {
        val store = guidStore(identityMap)
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertNull(stream.aggregate())
            stream.appendMany(sixLetters())
            session.saveChanges()

            val document = session.latest<SimpleAggregate>(style, streamId)!!
            assertEquals(streamId, document.id)
            assertEquals(listOf(1, 2, 3, 0), letters(document))
        }
    }

    // from_after_fetch_for_writing_guid_centric_brand_existing[_no_optimization | _with_optimization]
    @ParameterizedTest
    @MethodSource("stylesAndMaps")
    fun from_after_fetch_for_writing_guid_centric_brand_existing(style: FetchStyle, identityMap: Boolean) {
        val store = guidStore(identityMap)
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, sixLetters())
        session.saveChanges()

        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            stream.appendMany(DEvent(), DEvent())
            session.saveChanges()
            assertEquals(listOf(1, 2, 3, 2), letters(session.latest<SimpleAggregate>(style, streamId)))
        }
    }

    // from_after_fetch_for_writing_string_centric_brand_new[_in_batch]
    @ParameterizedTest
    @EnumSource(FetchStyle::class)
    fun from_after_fetch_for_writing_string_centric_brand_new(style: FetchStyle) {
        val store = stringStore()
        val streamId = UUID.randomUUID().toString()
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<SimpleAggregateAsString>(streamId).appendMany(sixLetters())
            session.saveChanges()
            assertEquals(listOf(1, 2, 3, 0), letters(session.latest<SimpleAggregateAsString>(style, streamId)))
        }
    }

    // from_after_fetch_for_writing_string_centric_existing[_in_batch]
    @ParameterizedTest
    @EnumSource(FetchStyle::class)
    fun from_after_fetch_for_writing_string_centric_existing(style: FetchStyle) {
        val store = stringStore()
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(SimpleAggregateAsString::class.java, streamId, sixLetters())
        session.saveChanges()

        store.lightweightSession().use { session ->
            session.events.fetchForWriting<SimpleAggregateAsString>(streamId).appendMany(DEvent(), DEvent())
            session.saveChanges()
            assertEquals(listOf(1, 2, 3, 2), letters(session.latest<SimpleAggregateAsString>(style, streamId)))
        }
    }

    // the matrix's inline_aggregate_fetches_latest_after_appending_more_events
    @Test
    fun fetches_latest_after_appending_more_events() {
        val store = guidStore()
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
        session.saveChanges()
        store.lightweightSession().use { other ->
            other.events.append(streamId, CEvent(), CEvent())
            other.saveChanges()
        }
        store.lightweightSession().use { assertEquals(listOf(1, 1, 2, 0), letters(it.events.fetchLatest<SimpleAggregate>(streamId))) }
    }

    // =========== the JVM's own

    /** Marten's plans differ here, so the answer does too: live applies the handle's events, inline is the stored document. */
    @Test
    fun the_events_of_a_handle_that_is_not_saved_are_in_a_live_answer_and_not_in_an_inline_one() {
        val store = guidStore()
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, sixLetters())
        session.saveChanges()

        store.lightweightSession().use { session ->
            session.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(DEvent())
            assertEquals(if (inline) 0 else 1, session.events.fetchLatest<SimpleAggregate>(streamId)!!.dCount)
            // whichever it was, the save writes the event once
            session.saveChanges()
        }
        store.lightweightSession().use { assertEquals(1, it.events.fetchLatest<SimpleAggregate>(streamId)!!.dCount) }
    }

    companion object {
        @JvmStatic
        fun stylesAndMaps(): List<Array<Any>> = FetchStyle.entries.flatMap { style -> listOf(arrayOf<Any>(style, true), arrayOf<Any>(style, false)) }
    }
}

class FetchLatestLiveAggregateTests : FetchLatestTestsBase("events_fetch_latest_live", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, inline = false)
class QuickFetchLatestLiveAggregateTests : FetchLatestTestsBase("events_fetch_latest_live_quick", EventAppendMode.QUICK, inline = false)
class FetchLatestInlineAggregateTests : FetchLatestTestsBase("events_fetch_latest_inline", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, inline = true)
class QuickFetchLatestInlineAggregateTests : FetchLatestTestsBase("events_fetch_latest_inline_quick", EventAppendMode.QUICK, inline = true)

class CounterStarted
class CounterBumped
class CounterReplaced

/** Marten's `MutableCounter`. */
class MutableCounter {
    var id: UUID = UUID(0L, 0L)
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: CounterBumped) { count++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: CounterReplaced): MutableCounter = MutableCounter().also { it.id = id; it.count = count }

    companion object {
        @JvmStatic @Suppress("UNUSED_PARAMETER") fun create(e: CounterStarted): MutableCounter = MutableCounter()
    }
}

/** Marten's `ImmutableCounter`. */
data class ImmutableCounter(val id: UUID, val count: Int) {
    @Suppress("UNUSED_PARAMETER") fun apply(e: CounterBumped): ImmutableCounter = copy(count = count + 1)
    @Suppress("UNUSED_PARAMETER") fun apply(e: CounterReplaced): ImmutableCounter = copy()

    companion object {
        @JvmStatic fun create(e: EventEnvelope<CounterStarted>): ImmutableCounter = ImmutableCounter(e.streamId(), 0)
    }
}

/**
 * Marten's `reading_after_fetch_for_writing_in_the_same_session` (#48): what the reads of a session answer after it
 * fetched the stream for writing, for an aggregate changed in place and one that is replaced, on each plan, with and
 * without the aggregates' identity map. The `Async` rows wait for `daemon-core`, and there is no dirty tracking.
 */
abstract class ReadingAfterFetchForWritingTests<T : Any>(schema: String, private val type: Class<T>, private val countOf: (T) -> Int) :
    OneOffConfigurationsContext(schema) {

    private fun startCountedOnce(lifecycle: ProjectionLifecycle, useIdentityMap: Boolean): UUID {
        storeOptions { options ->
            options.events { it.useIdentityMapForAggregates(useIdentityMap) }
            if (lifecycle == ProjectionLifecycle.INLINE) options.projections { it.snapshot(type, SnapshotLifecycle.INLINE) }
        }
        val streamId = UUID.randomUUID()
        session.events.startStream(type, streamId, CounterStarted(), CounterBumped())
        session.saveChanges()
        return streamId
    }

    private fun DocumentSession.projected(id: UUID): Int = countOf(events.projectLatest(type, id)!!)
    private fun DocumentSession.latest(id: UUID): Int = countOf(events.fetchLatest(type, id)!!)

    @ParameterizedTest
    @MethodSource("all")
    fun project_latest_applies_the_appended_event_once(lifecycle: ProjectionLifecycle, useIdentityMap: Boolean) {
        val streamId = startCountedOnce(lifecycle, useIdentityMap)
        store.lightweightSession().use { session ->
            session.events.fetchForWriting(type, streamId).appendOne(CounterBumped())
            assertEquals(2, session.projected(streamId))
        }
    }

    @ParameterizedTest
    @MethodSource("all")
    fun project_latest_answers_the_same_when_called_twice(lifecycle: ProjectionLifecycle, useIdentityMap: Boolean) {
        val streamId = startCountedOnce(lifecycle, useIdentityMap)
        store.lightweightSession().use { session ->
            session.events.fetchForWriting(type, streamId).appendOne(CounterBumped())
            assertEquals(2, session.projected(streamId))
            assertEquals(2, session.projected(streamId))
        }
    }

    @ParameterizedTest
    @MethodSource("all")
    fun project_latest_after_fetch_latest_applies_the_appended_event_once(lifecycle: ProjectionLifecycle, useIdentityMap: Boolean) {
        val streamId = startCountedOnce(lifecycle, useIdentityMap)
        store.lightweightSession().use { session ->
            session.events.fetchForWriting(type, streamId).appendOne(CounterBumped())
            session.events.fetchLatest(type, streamId)
            assertEquals(2, session.projected(streamId))
        }
    }

    @ParameterizedTest
    @MethodSource("all")
    fun committing_after_project_latest_leaves_the_aggregate_counted_once(lifecycle: ProjectionLifecycle, useIdentityMap: Boolean) {
        val streamId = startCountedOnce(lifecycle, useIdentityMap)
        store.lightweightSession().use { session ->
            session.events.fetchForWriting(type, streamId).appendOne(CounterBumped())
            session.events.projectLatest(type, streamId)
            session.saveChanges()
            assertEquals(2, session.latest(streamId))
        }
        store.lightweightSession().use { assertEquals(2, it.latest(streamId)) }
    }

    @ParameterizedTest
    @MethodSource("all")
    fun fetch_latest_answers_the_same_when_called_twice_after_the_commit(lifecycle: ProjectionLifecycle, useIdentityMap: Boolean) {
        val streamId = startCountedOnce(lifecycle, useIdentityMap)
        store.lightweightSession().use { session ->
            session.events.fetchForWriting(type, streamId).appendOne(CounterBumped())
            session.saveChanges()
            assertEquals(2, session.latest(streamId))
            assertEquals(2, session.latest(streamId))
        }
    }

    @ParameterizedTest
    @MethodSource("all")
    fun fetch_latest_answers_the_same_twice_when_an_event_replaces_the_aggregate(lifecycle: ProjectionLifecycle, useIdentityMap: Boolean) {
        val streamId = startCountedOnce(lifecycle, useIdentityMap)
        store.lightweightSession().use { session ->
            session.events.fetchForWriting(type, streamId).appendMany(CounterBumped(), CounterReplaced())
            session.saveChanges()
            assertEquals(2, session.latest(streamId))
            assertEquals(2, session.latest(streamId))
        }
    }

    @ParameterizedTest
    @MethodSource("all")
    fun project_latest_applies_an_event_appended_after_the_commit(lifecycle: ProjectionLifecycle, useIdentityMap: Boolean) {
        val streamId = startCountedOnce(lifecycle, useIdentityMap)
        store.lightweightSession().use { session ->
            session.events.fetchForWriting(type, streamId).appendOne(CounterBumped())
            session.saveChanges()
            session.events.append(streamId, CounterBumped())
            assertEquals(3, session.projected(streamId))
        }
    }

    // marten#6106: in an identity session with the aggregates' identity map off, every read after the commit answered
    // the snapshot from before it
    @ParameterizedTest
    @MethodSource("allWithTracking")
    fun fetch_latest_after_the_commit_returns_the_committed_aggregate(
        lifecycle: ProjectionLifecycle, useIdentityMap: Boolean, tracking: DocumentTracking,
    ) {
        val streamId = startCountedOnce(lifecycle, useIdentityMap)
        store.openSession(SessionOptions.builder().tracking(tracking).build()).use { session ->
            session.events.fetchForWriting(type, streamId).appendOne(CounterBumped())
            session.saveChanges()
            assertEquals(2, session.latest(streamId))
            assertEquals(2, session.latest(streamId))
        }
    }

    companion object {
        private val lifecycles get() = listOf(ProjectionLifecycle.LIVE, ProjectionLifecycle.INLINE)

        @JvmStatic
        fun all(): List<Array<Any>> = listOf(true, false).flatMap { map -> lifecycles.map { arrayOf<Any>(it, map) } }

        @JvmStatic
        fun allWithTracking(): List<Array<Any>> = lifecycles.flatMap { lifecycle ->
            listOf(true, false).flatMap { map -> DocumentTracking.entries.map { arrayOf<Any>(lifecycle, map, it) } }
        }
    }
}

class ReadingAfterFetchForWritingAMutableAggregateTests :
    ReadingAfterFetchForWritingTests<MutableCounter>("events_reading_after_fetch_mutable", MutableCounter::class.java, { it.count })

class ReadingAfterFetchForWritingAnImmutableAggregateTests :
    ReadingAfterFetchForWritingTests<ImmutableCounter>("events_reading_after_fetch_immutable", ImmutableCounter::class.java, { it.count })

data class Bug5144PaymentId(val value: UUID)
data class Bug5144InvoiceId(val value: String)
class Bug5144PaymentRaised(var amount: Int = 0)
class Bug5144PaymentSettled(var amount: Int = 0)

class Bug5144Payment {
    var id: Bug5144PaymentId? = null
    var outstanding: Int = 0

    fun apply(e: Bug5144PaymentSettled) { outstanding -= e.amount }

    companion object {
        @JvmStatic
        fun create(e: EventEnvelope<Bug5144PaymentRaised>): Bug5144Payment =
            Bug5144Payment().also { it.id = Bug5144PaymentId(e.streamId()); it.outstanding = e.data().amount }
    }
}

class Bug5144Invoice {
    var id: Bug5144InvoiceId? = null
    var outstanding: Int = 0

    fun apply(e: Bug5144PaymentSettled) { outstanding -= e.amount }

    companion object {
        @JvmStatic
        fun create(e: EventEnvelope<Bug5144PaymentRaised>): Bug5144Invoice =
            Bug5144Invoice().also { it.id = Bug5144InvoiceId(e.streamKey()!!); it.outstanding = e.data().amount }
    }
}

class Bug4214PaymentCreated
class Bug4214PaymentVerified
class Bug4214PaymentCanceled
enum class Bug4214PaymentState { CREATED, VERIFIED, CANCELED }
data class Bug4214PaymentId(val value: UUID)

class Bug4214Payment {
    var id: Bug4214PaymentId? = null
    var state: Bug4214PaymentState = Bug4214PaymentState.CREATED

    @Suppress("UNUSED_PARAMETER") fun apply(e: Bug4214PaymentVerified) { state = Bug4214PaymentState.VERIFIED }
    @Suppress("UNUSED_PARAMETER") fun apply(e: Bug4214PaymentCanceled) { state = Bug4214PaymentState.CANCELED }

    companion object {
        @JvmStatic
        fun create(e: EventEnvelope<Bug4214PaymentCreated>): Bug4214Payment = Bug4214Payment().also { it.id = Bug4214PaymentId(e.streamId()) }
    }
}

class Bug2281Created(var name: String = "", var status: Int = 0)
class Bug2281StatusChanged(var newStatus: Int = 0)

class Bug2281Entity {
    var id: UUID? = null
    var name: String = ""
    var status: Int = 0

    fun apply(e: Bug2281StatusChanged) { status = e.newStatus }

    companion object {
        @JvmStatic
        fun create(e: Bug2281Created): Bug2281Entity = Bug2281Entity().also { it.name = e.name; it.status = e.status }
    }
}

class Bug6148Tick
data class Bug6148CounterId(val value: UUID)

class Bug6148TypedCounter {
    var id: Bug6148CounterId? = null
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: Bug6148Tick) { count++ }
}

class Bug6422Counted
class Bug6422Reference(var id: UUID = UUID.randomUUID())
class Bug6422Tally {
    var id: UUID = UUID(0L, 0L)
    var counted: Int = 0
    var references: Int = 0
}

/** Marten's `Bug6422TallyProjection`: its fold reads through the session. There a count of a query, here the documents by id. */
class Bug6422TallyProjection(private val references: List<UUID>) : SingleStreamProjection<Bug6422Tally, UUID, Any>() {
    override fun evolveAsync(
        snapshot: Bug6422Tally?, id: UUID, session: ProjectionSession, event: EventEnvelope<out Any>,
    ): CompletionStage<Bug6422Tally?> {
        val tally = snapshot ?: Bug6422Tally().also { it.id = id }
        tally.counted++
        tally.references = references.count { session.load(Bug6422Reference::class.java, it) != null }
        return CompletableFuture.completedFuture(tally)
    }
}

/** A `fetchForWriting` in each of its forms, for Marten's `Bug6422Fetch`. */
enum class FetchCall {
    FOR_WRITING, FOR_WRITING_WITH_EXPECTED_VERSION, FOR_EXCLUSIVE_WRITING, MANY_FOR_WRITING, LATEST, FOR_WRITING_IN_A_BATCH, LATEST_IN_A_BATCH;

    fun <T : Any> fetch(session: DocumentSession, type: Class<T>, id: UUID, version: Long): T? = when (this) {
        FOR_WRITING -> session.events.fetchForWriting(type, id).aggregate()
        FOR_WRITING_WITH_EXPECTED_VERSION -> session.events.fetchForWriting(type, id, version).aggregate()
        FOR_EXCLUSIVE_WRITING -> session.events.fetchForExclusiveWriting(type, id).aggregate()
        MANY_FOR_WRITING -> session.events.fetchManyForWriting(type, listOf(id)).single().aggregate()
        LATEST -> session.events.fetchLatest(type, id)
        FOR_WRITING_IN_A_BATCH -> session.batched { it.fetchForWriting(type, id) }.aggregate()
        LATEST_IN_A_BATCH -> session.batched { it.fetchLatest(type, id) }
    }
}

/** Marten's fetch tests that are named for a bug or live beside another feature (#48), each by its name there. */
class FetchLatestRegressionTests : OneOffConfigurationsContext("events_fetch_latest_regressions") {
    private val rows = TestRows({ dataSource() }, { schemaName })
    private var single: SingleConnectionDataSource? = null

    override fun dataSource(): DataSource = single ?: super.dataSource()

    // =========== Marten: FetchForWriting/Bug_5144_strong_typed_id_fetch_overloads.cs

    private fun paymentStore(lifecycle: ProjectionLifecycle = ProjectionLifecycle.INLINE): DocumentStore = storeOptions { options ->
        if (lifecycle == ProjectionLifecycle.INLINE) options.projections { it.snapshot(Bug5144Payment::class.java, SnapshotLifecycle.INLINE) }
    }

    private fun raised(vararg events: Any): UUID = session.events.startNewStream(Bug5144Payment::class.java, *events).id().also { session.saveChanges() }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun fetch_for_writing_by_a_guid_backed_strong_typed_id(lifecycle: ProjectionLifecycle) {
        val store = paymentStore(lifecycle)
        val streamId = raised(Bug5144PaymentRaised(100))
        store.lightweightSession().use { session ->
            val payment = session.events.fetchForWriting<Bug5144Payment>(Bug5144PaymentId(streamId)).aggregate()!!
            assertEquals(Bug5144PaymentId(streamId), payment.id)
            assertEquals(100, payment.outstanding)
        }
    }

    @Test
    fun fetch_for_exclusive_writing_by_a_strong_typed_id() {
        val store = paymentStore()
        val streamId = raised(Bug5144PaymentRaised(60))
        store.lightweightSession().use { session ->
            assertEquals(60, session.events.fetchForExclusiveWriting<Bug5144Payment>(Bug5144PaymentId(streamId)).aggregate()!!.outstanding)
        }
    }

    @Test
    fun fetch_latest_by_a_strong_typed_id() {
        val store = paymentStore()
        val streamId = raised(Bug5144PaymentRaised(100), Bug5144PaymentSettled(40))
        store.lightweightSession().use { session ->
            assertEquals(60, session.events.fetchLatest<Bug5144Payment>(Bug5144PaymentId(streamId))!!.outstanding)
        }
    }

    @Test
    fun fetch_for_writing_by_a_string_backed_strong_typed_id() {
        val store = storeOptions { options ->
            options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
            options.projections { it.snapshot(Bug5144Invoice::class.java, SnapshotLifecycle.INLINE) }
        }
        val key = "invoice/" + UUID.randomUUID()
        session.events.startStream(Bug5144Invoice::class.java, key, Bug5144PaymentRaised(25))
        session.saveChanges()
        store.lightweightSession().use { session ->
            val invoice = session.events.fetchForWriting<Bug5144Invoice>(Bug5144InvoiceId(key)).aggregate()!!
            assertEquals(key, invoice.id!!.value)
            assertEquals(25, invoice.outstanding)
        }
    }

    @Test
    fun an_unknown_strong_typed_id_yields_an_empty_handle() {
        paymentStore()
        val stream = session.events.fetchForWriting<Bug5144Payment>(Bug5144PaymentId(UUID.randomUUID()))
        assertNull(stream.aggregate())
        assertEquals(0L, stream.startingVersion())
    }

    // =========== Marten: FetchForWriting/Bug_6147_6148_fetch_plan_folds.cs. Its theory on the write cache is with the
    // cache's tests; its two on a natural key wait for `natural-keys`

    private fun typedCounterStore(identityMapForAggregates: Boolean): DocumentStore = storeOptions { options ->
        options.projections { it.snapshot(Bug6148TypedCounter::class.java, SnapshotLifecycle.INLINE) }
        options.events { it.useIdentityMapForAggregates(identityMapForAggregates) }
    }

    private fun tickedOnce(): UUID = session.events.startNewStream(Bug6148TypedCounter::class.java, Bug6148Tick()).id().also { session.saveChanges() }

    @ParameterizedTest
    @CsvSource("true,false", "false,false", "false,true")
    fun project_latest_on_an_inline_strong_typed_id_aggregate_stores_the_committed_count(identityMapForAggregates: Boolean, identitySession: Boolean) {
        val store = typedCounterStore(identityMapForAggregates)
        val id = tickedOnce()
        (if (identitySession) store.identitySession() else store.lightweightSession()).use { session ->
            session.events.fetchForWriting<Bug6148TypedCounter>(id).appendOne(Bug6148Tick())
            assertEquals(2, session.events.projectLatest<Bug6148TypedCounter>(id)!!.count)
            session.saveChanges()
        }
        store.querySession().use { query ->
            assertEquals(2, query.load(Bug6148TypedCounter::class.java, Bug6148CounterId(id))!!.count)
            assertEquals(2, query.events.aggregateStream<Bug6148TypedCounter>(id)!!.count)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun fetch_latest_on_an_inline_strong_typed_id_aggregate(identityMapForAggregates: Boolean) {
        val store = typedCounterStore(identityMapForAggregates)
        val id = tickedOnce()
        store.lightweightSession().use { session ->
            assertEquals(1, session.events.fetchLatest<Bug6148TypedCounter>(id)!!.count)
            assertEquals(1, session.events.fetchLatest<Bug6148TypedCounter>(Bug6148CounterId(id))!!.count)
            session.events.append(id, Bug6148Tick())
            assertEquals(2, session.events.projectLatest<Bug6148TypedCounter>(id)!!.count)
        }
    }

    // =========== Marten: FetchForWriting/Bug_6422_fold_after_the_event_reader_is_closed.cs

    @ParameterizedTest
    @EnumSource(FetchCall::class)
    fun a_fold_that_queries_the_session_needs_one_connection(fetch: FetchCall) {
        // One connection, which refuses to be handed out twice: a fold that needs a second one while the read holds
        // the first fails
        SingleConnectionDataSource().use { connection ->
            single = connection
            val references = listOf(Bug6422Reference(), Bug6422Reference())
            val store = storeOptions { options ->
                options.projections { it.add(Bug6422TallyProjection(references.map(Bug6422Reference::id)), ProjectionLifecycle.LIVE) }
                options.registerDocumentType(Bug6422Reference::class.java)
            }
            val streamId = UUID.randomUUID()
            store.storage.applyAllConfiguredChangesToDatabase()
            store.lightweightSession().use { setup ->
                setup.store(references[0], references[1])
                setup.events.startStream(Bug6422Tally::class.java, streamId, Bug6422Counted(), Bug6422Counted(), Bug6422Counted())
                setup.saveChanges()
            }
            store.lightweightSession().use { session ->
                val tally = fetch.fetch(session, Bug6422Tally::class.java, streamId, 3)!!
                assertEquals(3, tally.counted)
                assertEquals(2, tally.references)
            }
            store.close()
        }
    }

    // =========== Marten: fetching_live_aggregates_for_writing.cs, using_a_custom_projection[_that_has_string_as_id]_fetch_latest

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun using_a_custom_projection_fetch_latest(lifecycle: ProjectionLifecycle) {
        val store = storeOptions { options -> options.projections { it.add(ExplicitCounter(), lifecycle) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(CountedAggregate::class.java, streamId, AEvent(), AEvent(), BEvent(), CEvent(), CEvent(), CEvent())
        session.saveChanges()
        store.lightweightSession().use {
            val aggregate = it.events.fetchLatest<CountedAggregate>(streamId)!!
            assertEquals(listOf(2, 1, 3, 0), listOf(aggregate.aCount, aggregate.bCount, aggregate.cCount, aggregate.dCount))
        }
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun using_a_custom_projection_that_has_string_as_id_fetch_latest(lifecycle: ProjectionLifecycle) {
        val store = storeOptions { options ->
            options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
            options.projections { it.add(ExplicitCounterThatHasStringId(), lifecycle) }
        }
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(CountedAsString::class.java, streamId, AEvent(), AEvent(), BEvent(), CEvent(), CEvent(), CEvent())
        session.saveChanges()
        store.lightweightSession().use {
            val aggregate = it.events.fetchLatest<CountedAsString>(streamId)!!
            assertEquals(listOf(2, 1, 3, 0), listOf(aggregate.aCount, aggregate.bCount, aggregate.cCount, aggregate.dCount))
        }
    }

    // =========== Marten: ValueTypeTests/Bugs/Bug_4214_identity_map_strong_typed_ids.cs

    private fun verifiedPayment(lifecycle: ProjectionLifecycle): UUID {
        storeOptions { options ->
            options.events { it.useIdentityMapForAggregates(true) }
            if (lifecycle == ProjectionLifecycle.INLINE) options.projections { it.snapshot(Bug4214Payment::class.java, SnapshotLifecycle.INLINE) }
        }
        return session.events.startNewStream(Bug4214Payment::class.java, Bug4214PaymentCreated(), Bug4214PaymentVerified()).id()
            .also { session.saveChanges() }
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun fetch_for_writing_with_identity_map_and_strong_typed_guid_id(lifecycle: ProjectionLifecycle) {
        val id = verifiedPayment(lifecycle)
        assertEquals(Bug4214PaymentState.VERIFIED, session.events.fetchForWriting<Bug4214Payment>(id).aggregate()!!.state)
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun fetch_for_writing_twice_with_identity_map_and_strong_typed_guid_id(lifecycle: ProjectionLifecycle) {
        val id = verifiedPayment(lifecycle)
        session.events.fetchForWriting<Bug4214Payment>(id).appendOne(Bug4214PaymentCanceled())
        session.saveChanges()
        assertEquals(Bug4214PaymentState.CANCELED, session.events.fetchForWriting<Bug4214Payment>(id).aggregate()!!.state)
    }

    // =========== Marten: Bugs/Appending/Bug_2281_stream_action_without_events_save_changes_throws.cs

    private fun statusesAfterChangingTheZeros(vararg statuses: Int): List<Int> {
        val store = storeOptions { options -> options.projections { it.snapshot(Bug2281Entity::class.java, SnapshotLifecycle.INLINE) } }
        val ids = statuses.map { status ->
            session.events.startNewStream(Bug2281Entity::class.java, Bug2281Created("entity", status)).id().also { session.saveChanges() }
        }
        store.lightweightSession().use { session ->
            for (stream in ids.map { session.events.fetchForWriting<Bug2281Entity>(it) }) {
                if (stream.aggregate()!!.status == 0) stream.appendOne(Bug2281StatusChanged(1))
            }
            session.saveChanges()
        }
        return store.querySession().use { session -> ids.map { session.load(Bug2281Entity::class.java, it)!!.status } }
    }

    @Test
    fun should_be_able_to_save_changes_when_stream_action_does_not_have_any_events() {
        assertEquals(listOf(1, 2), statusesAfterChangingTheZeros(0, 2))
    }

    @Test
    fun should_be_able_to_save_changes_when_no_stream_action_has_any_events() {
        assertEquals(listOf(2, 2), statusesAfterChangingTheZeros(2, 2))
    }

    // =========== Marten: empty_stream_identity_is_not_a_wildcard.cs (a null key is the language's refusal)

    @Test
    fun the_batched_fetch_latest_of_an_empty_or_null_key_does_not_fold_the_whole_store() {
        val store = storeOptions { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }
        for (key in listOf("one", "two")) session.events.startStream(key, AEvent(), BEvent())
        session.saveChanges()
        store.lightweightSession().use { session ->
            val batch = session.createBatchQuery()
            val latest = batch.events.fetchLatest(SimpleAggregateAsString::class.java, "")
            batch.execute()
            assertNull(latest.get())
        }
    }

    // =========== Marten: marking_events_as_skipped_as_Guid_identified.cs, applies_to_fetch_latest_as_live, and
    // ..._as_string_identified.cs, applies_to_fetch_fetch_for_writing_as_live

    @Test
    fun applies_to_fetch_latest_and_to_fetch_for_writing_as_live() {
        val store = storeOptions { }
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()
        assertEquals(1, rows.update("mt_events", "is_skipped = true", "where stream_id = ? and version = 3", streamId))
        store.lightweightSession().use { session ->
            assertEquals(0, session.events.fetchLatest<SimpleAggregate>(streamId)!!.cCount)
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(0, stream.aggregate()!!.cCount)
            assertEquals(3L, stream.startingVersion())
        }
    }

    // =========== Marten: Aggregation/using_apply_metadata.cs, use_with_fetch_latest

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun use_with_fetch_latest(lifecycle: ProjectionLifecycle) {
        storeOptions { options ->
            options.projections { it.add(ItemProjection(), lifecycle) }
            options.events { it.headersEnabled(true) }
        }
        session.setHeader("last-modified-by", "Glenn Frey")
        val id = session.events.startNewStream(Item::class.java, ItemStarted("Blue item")).id()
        session.saveChanges()
        session.events.append(id, ItemWorked(), ItemWorked(), ItemFinished())
        session.saveChanges()

        val item = session.events.fetchLatest<Item>(id)!!
        assertEquals("Glenn Frey", item.lastModifiedBy)
        assertEquals(4L, item.version)
    }

    // =========== Marten: Bugs/Aggregation/Bug_6230_quick_append_inline_snapshot_version.cs, its FetchLatest

    @ParameterizedTest
    @EnumSource(EventAppendMode::class, names = ["QUICK", "QUICK_WITH_SERVER_TIMESTAMPS"])
    fun inline_snapshot_version_after_a_plain_append(mode: EventAppendMode) {
        val store = storeOptions { options ->
            options.events { it.appendMode(mode) }
            options.projections { it.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE) }
        }
        val id = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(VersionedThing::class.java, id, Started()); it.saveChanges() }
        store.lightweightSession().use { it.events.append(id, Moved()); it.saveChanges() }
        store.lightweightSession().use { session ->
            val latest = session.events.fetchLatest<VersionedThing>(id)!!
            assertEquals(1, latest.moves)
            assertEquals(2, latest.version)
        }
    }
}

/**
 * What the reads of the latest aggregate send, counted on the wire (#48): one round trip, or none where the session
 * already holds what they answer with. Marten sends one command for each too (measured, `docs/marten/EVENTS.md`).
 */
class FetchLatestRoundTripTests : StoreContext<FetchLatestRoundTripsFixture>(FetchLatestRoundTripsFixture::class.java) {
    private fun started(type: Class<*>, vararg events: Any): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use { it.events.startStream(type, id, *events); it.saveChanges() }
    }

    private fun live(): UUID = started(SimpleAggregate::class.java, AEvent(), BEvent())
    private fun inline(): UUID = started(VersionedThing::class.java, Started(), Moved())

    private fun <T> counted(expected: Int, call: () -> T): T = WireCounter().use { wire ->
        val answer = call()
        assertEquals(expected, wire.roundTrips(), wire.messages().joinToString("\n"))
        assertFalse(fixture.connection.isCheckedOut, "a read-committed session holds nothing between its calls")
        answer
    }

    @Test
    fun fetch_latest_is_one_round_trip_on_either_plan() {
        val live = live()
        val inline = inline()
        store.lightweightSession().use { session ->
            assertEquals(1, counted(1) { session.events.fetchLatest<SimpleAggregate>(live) }!!.bCount)
            assertEquals(1, counted(1) { session.events.fetchLatest<VersionedThing>(inline) }!!.moves)
            assertNull(counted(1) { session.events.fetchLatest<SimpleAggregate>(UUID.randomUUID()) })
            assertNull(counted(1) { session.events.fetchLatest<VersionedThing>(UUID.randomUUID()) })
        }
    }

    @Test
    fun fetch_latest_after_a_fetch_for_writing_reads_nothing() {
        val live = live()
        val inline = inline()
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<SimpleAggregate>(live).appendOne(CEvent())
            session.events.fetchForWriting<VersionedThing>(inline).appendOne(Moved())
            session.saveChanges()
            assertEquals(1, counted(0) { session.events.fetchLatest<SimpleAggregate>(live) }!!.cCount)
            assertEquals(2, counted(0) { session.events.fetchLatest<VersionedThing>(inline) }!!.moves)
            // the live handle was used up by the first answer; the second reads the stream
            assertEquals(1, counted(1) { session.events.fetchLatest<SimpleAggregate>(live) }!!.cCount)
        }
    }

    @Test
    fun project_latest_is_the_read_of_fetch_latest_and_nothing_more() {
        val live = live()
        val inline = inline()
        store.lightweightSession().use { session ->
            session.events.append(live, CEvent())
            session.events.append(inline, Moved())
            assertEquals(1, counted(1) { session.events.projectLatest<SimpleAggregate>(live) }!!.cCount)
            assertEquals(2, counted(1) { session.events.projectLatest<VersionedThing>(inline) }!!.moves)
        }
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<SimpleAggregate>(live).appendOne(CEvent())
            assertEquals(1, counted(0) { session.events.projectLatest<SimpleAggregate>(live) }!!.cCount)
        }
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<SimpleAggregate>(live).appendOne(CEvent())
            assertEquals(1, counted(0) { session.events.projectLatestForCommit<SimpleAggregate>(live) }!!.cCount)
        }
    }

    @Test
    fun writing_to_an_aggregate_is_the_fetch_the_composite_and_the_commit() {
        val live = live()
        val inline = inline()
        store.lightweightSession().use { session ->
            counted(3) { session.events.writeToAggregate<SimpleAggregate>(live) { it.appendOne(CEvent()) } }
            counted(3) { session.events.writeToAggregate<VersionedThing>(inline) { it.appendOne(Moved()) } }
            counted(3) { session.events.writeExclusivelyToAggregate<SimpleAggregate>(live) { it.appendOne(CEvent()) } }
            assertEquals(2, session.events.fetchLatest<VersionedThing>(inline)!!.moves)
        }
        store.lightweightSession().use { assertEquals(2, it.events.fetchLatest<SimpleAggregate>(live)!!.cCount) }
    }
}

class FetchLatestRoundTripsFixture : StoreFixture("events_fetch_latest_round_trips") {
    val connection = SingleConnectionDataSource()

    override fun dataSource(): DataSource = connection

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
