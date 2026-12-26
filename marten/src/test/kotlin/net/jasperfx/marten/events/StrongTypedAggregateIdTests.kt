package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentIdTypeMismatchException
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.OffsetDateTime
import java.util.UUID

/** Marten's `PaymentId`: there a `[StronglyTypedId(Template.Guid)]` struct, here a type wrapping the stream's `UUID`. */
data class PaymentId(val value: UUID)

/** Marten's `Payment2Id`, for a store whose streams are named by a string. */
data class Payment2Id(val value: String)

enum class PaymentState { Created, Initialized, Canceled, Verified }

class PaymentCreated(var createdAt: OffsetDateTime = OffsetDateTime.MIN)
class PaymentCanceled(var canceledAt: OffsetDateTime = OffsetDateTime.MIN)
class PaymentVerified(var verifiedAt: OffsetDateTime = OffsetDateTime.MIN)

/** Marten's `Payment`: its id is a strong-typed id around the stream's. */
class Payment {
    var id: PaymentId? = null
    var createdAt: OffsetDateTime? = null
    var state: PaymentState = PaymentState.Created

    @Suppress("UNUSED_PARAMETER") fun apply(event: PaymentCanceled) { state = PaymentState.Canceled }
    @Suppress("UNUSED_PARAMETER") fun apply(event: PaymentVerified) { state = PaymentState.Verified }

    companion object {
        @JvmStatic
        fun create(event: EventEnvelope<PaymentCreated>): Payment = Payment().also {
            it.id = PaymentId(event.streamId())
            it.createdAt = event.data().createdAt
            it.state = PaymentState.Created
        }
    }
}

/** Marten's `Payment2`. */
class Payment2 {
    var id: Payment2Id? = null
    var createdAt: OffsetDateTime? = null
    var state: PaymentState = PaymentState.Created

    @Suppress("UNUSED_PARAMETER") fun apply(event: PaymentCanceled) { state = PaymentState.Canceled }
    @Suppress("UNUSED_PARAMETER") fun apply(event: PaymentVerified) { state = PaymentState.Verified }

    companion object {
        @JvmStatic
        fun create(event: EventEnvelope<PaymentCreated>): Payment2 = Payment2().also {
            it.id = Payment2Id(event.streamKey()!!)
            it.createdAt = event.data().createdAt
            it.state = PaymentState.Created
        }
    }
}

/** An aggregate that leaves its strong-typed id for the store to write. */
class UnassignedPayment {
    var id: PaymentId? = null
    var version: Int = 0
    var verified: Boolean = false

    @Suppress("UNUSED_PARAMETER") fun apply(event: PaymentCreated) {}
    @Suppress("UNUSED_PARAMETER") fun apply(event: PaymentVerified) { verified = true }
}

/**
 * An aggregate whose id is a strong-typed id around the stream's `UUID` or `String` key (#46), in the schema
 * `events_strong_typed_ids`: Marten 10.7.0's `using_guid_based_strong_typed_id_for_aggregate_identity` and
 * `using_string_based_strong_typed_id_for_aggregate_identity`, by name. Their `Async` rows and
 * `can_utilize_strong_typed_id_with_async_aggregation` wait for `daemon-core`.
 *
 * Marten's `opts.Projections.Add(new SingleStreamProjection<Payment, PaymentId>(), lifecycle)` is a projection
 * with no code of its own over the aggregate's conventional methods: `projections.liveStreamAggregation(type)` and
 * `projections.snapshot(type, INLINE)` here.
 */
abstract class StrongTypedAggregateIdTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val now: OffsetDateTime get() = OffsetDateTime.now()

    // =========== Marten: Aggregation/using_guid_based_strong_typed_id_for_aggregate_identity.cs

    @Test
    fun can_utilize_strong_typed_id_in_aggregate_stream() {
        val id = session.events.startNewStream(Payment::class.java, PaymentCreated(now), PaymentVerified(now)).id()
        session.saveChanges()

        val payment = session.events.aggregateStream<Payment>(id)!!
        assertEquals(id, payment.id!!.value)
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun use_fetch_for_writing(lifecycle: ProjectionLifecycle) {
        storeOptions {
            it.projections { p ->
                if (lifecycle == ProjectionLifecycle.INLINE) p.snapshot(Payment::class.java, SnapshotLifecycle.INLINE)
                else p.liveStreamAggregation(Payment::class.java)
            }
        }
        val id = session.events.startNewStream(Payment::class.java, PaymentCreated(now), PaymentVerified(now)).id()
        session.saveChanges()

        val stream = session.events.fetchForWriting(Payment::class.java, id)
        assertEquals(id, stream.aggregate()!!.id!!.value)
    }

    @Test
    fun can_utilize_strong_typed_id_in_with_inline_aggregations() {
        storeOptions { it.projections { p -> p.snapshot(Payment::class.java, SnapshotLifecycle.INLINE) } }
        val id = session.events.startNewStream(Payment::class.java, PaymentCreated(now), PaymentVerified(now)).id()
        session.saveChanges()

        val payment = session.load(Payment::class.java, PaymentId(id))!!
        assertEquals(PaymentState.Verified, payment.state)

        // and the snapshot goes on from its row at the next append
        session.events.append(id, PaymentCanceled(now))
        session.saveChanges()
        store.querySession().use { query ->
            val stored = query.load(Payment::class.java, PaymentId(id))!!
            assertEquals(PaymentState.Canceled, stored.state)
            assertEquals(PaymentId(id), stored.id)
            assertEquals(3L, query.metadataFor(stored)!!.currentRevision)
        }
    }

    // =========== Marten: Aggregation/using_string_based_strong_typed_id_for_aggregate_identity.cs

    @Test
    fun can_utilize_strong_typed_id_in_aggregate_stream_with_a_string_key() {
        storeOptions { it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) } }
        val id = UUID.randomUUID().toString()
        session.events.startStream(Payment2::class.java, id, PaymentCreated(now), PaymentVerified(now))
        session.saveChanges()

        val payment = session.events.aggregateStream<Payment2>(id)!!
        assertEquals(id, payment.id!!.value)
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun use_fetch_for_writing_with_a_string_key(lifecycle: ProjectionLifecycle) {
        storeOptions {
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) }
            it.projections { p ->
                if (lifecycle == ProjectionLifecycle.INLINE) p.snapshot(Payment2::class.java, SnapshotLifecycle.INLINE)
                else p.liveStreamAggregation(Payment2::class.java)
            }
        }
        val id = UUID.randomUUID().toString()
        session.events.startStream(Payment2::class.java, id, PaymentCreated(now), PaymentVerified(now))
        session.saveChanges()

        val stream = session.events.fetchForWriting(Payment2::class.java, id)
        assertEquals(id, stream.aggregate()!!.id!!.value)
    }

    @Test
    fun can_utilize_strong_typed_id_in_with_inline_aggregations_with_a_string_key() {
        storeOptions {
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) }
            it.projections { p -> p.snapshot(Payment2::class.java, SnapshotLifecycle.INLINE) }
        }
        val id = UUID.randomUUID().toString()
        session.events.startStream(Payment2::class.java, id, PaymentCreated(now), PaymentVerified(now))
        session.saveChanges()

        val payment = session.load(Payment2::class.java, Payment2Id(id))!!
        assertEquals(PaymentState.Verified, payment.state)
    }

    // =========== The JVM's own

    @Test
    fun the_store_writes_the_wrapped_id_and_the_version_to_an_aggregate_that_leaves_them_alone() {
        storeOptions { it.projections { p -> p.snapshot(UnassignedPayment::class.java, SnapshotLifecycle.INLINE) } }
        val id = session.events.startNewStream(UnassignedPayment::class.java, PaymentCreated(now), PaymentVerified(now)).id()
        session.saveChanges()

        val live = session.events.aggregateStream<UnassignedPayment>(id, 1)!!
        assertEquals(PaymentId(id), live.id)
        assertEquals(1, live.version)
        assertEquals(false, live.verified)

        val lastKnown = session.events.aggregateStreamToLastKnown<UnassignedPayment>(id)!!
        assertEquals(PaymentId(id), lastKnown.id)
        assertEquals(2, lastKnown.version)

        val stored = session.load(UnassignedPayment::class.java, PaymentId(id))!!
        assertEquals(PaymentId(id), stored.id)
        assertEquals(true, stored.verified)

        // the document is loaded by the wrapped id, as any document with a strong-typed id is
        assertThrows(DocumentIdTypeMismatchException::class.java) { session.load(UnassignedPayment::class.java, id) }
        assertNull(session.load(UnassignedPayment::class.java, PaymentId(UUID.randomUUID())))
    }
}

class StrongTypedAggregateIdTests : StrongTypedAggregateIdTestsBase("events_strong_typed_ids", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickStrongTypedAggregateIdTests : StrongTypedAggregateIdTestsBase("events_strong_typed_ids_quick", EventAppendMode.QUICK)
