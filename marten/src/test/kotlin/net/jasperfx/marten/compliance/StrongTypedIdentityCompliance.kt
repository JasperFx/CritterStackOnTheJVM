package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.aggregateStream
import net.jasperfx.marten.events.fetchForExclusiveWriting
import net.jasperfx.marten.events.fetchForWriting
import net.jasperfx.marten.events.fetchLatest
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal
import java.util.UUID

// ---- Strong-typed identity events and aggregates ----

/**
 * A Guid-backed strong-typed identifier, hand-rolled against the documented shape: a type wrapping one value, with a
 * constructor taking it. C#'s is a `readonly record struct`; the JVM's twin is a record-like data class.
 */
data class CompliancePaymentId(val value: UUID)

/** String-backed strong-typed identifier. Same shape, different simple type. */
data class ComplianceInvoiceId(val value: String)

data class PaymentRaised(val amount: BigDecimal = BigDecimal.ZERO)

data class PaymentSettled(val amount: BigDecimal = BigDecimal.ZERO)

data class InvoiceIssued(val customer: String = "")

class InvoicePaid

class CompliancePayment {
    var id: CompliancePaymentId? = null
    var outstanding: BigDecimal = BigDecimal.ZERO
    var settled: Boolean = false

    fun apply(e: PaymentSettled) {
        outstanding -= e.amount
        settled = outstanding <= BigDecimal.ZERO
    }

    companion object {
        @JvmStatic
        fun create(e: EventEnvelope<PaymentRaised>): CompliancePayment = CompliancePayment().also {
            it.id = CompliancePaymentId(e.streamId())
            it.outstanding = e.data().amount
        }
    }
}

class ComplianceInvoice {
    var id: ComplianceInvoiceId? = null
    var customer: String = ""
    var paid: Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: InvoicePaid) { paid = true }

    companion object {
        @JvmStatic
        fun create(e: EventEnvelope<InvoiceIssued>): ComplianceInvoice = ComplianceInvoice().also {
            it.id = ComplianceInvoiceId(e.streamKey()!!)
            it.customer = e.data().customer
        }
    }
}

/**
 * The suite's configuration: `compliance_strong_typed`, with the payment kept as an inline snapshot. C#'s
 * `RegisterValueType<CompliancePaymentId>()` has no twin: the store takes a type wrapping one value as an id by its
 * shape.
 */
class ComplianceStrongTypedFixture : StoreFixture("compliance_strong_typed") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(PaymentRaised::class.java, PaymentSettled::class.java)) }
        options.projections { it.snapshot(CompliancePayment::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** `_liveConfiguration`: `compliance_strong_typed_live`, the payment built from its events only. */
class ComplianceStrongTypedLiveFixture : StoreFixture("compliance_strong_typed_live") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(PaymentRaised::class.java, PaymentSettled::class.java)) }
    }
}

/** `_stringConfiguration`: `compliance_strong_typed_string`, string stream keys, the invoice kept as an inline snapshot. */
class ComplianceStrongTypedStringFixture : StoreFixture("compliance_strong_typed_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.streamIdentity(StreamIdentity.AS_STRING).addEventTypes(listOf(InvoiceIssued::class.java, InvoicePaid::class.java)) }
        options.projections { it.snapshot(ComplianceInvoice::class.java, SnapshotLifecycle.INLINE) }
    }
}

/**
 * An aggregate whose id is a strong-typed identifier, a type wrapping the stream's `UUID` or `String` key:
 * JasperFx.Events.ComplianceTests' `Suites/StrongTypedIdentityCompliance.cs` at JasperFx 3.35.0.
 *
 * Two facts fold a stream live and find the wrapped id on the aggregate, on stores that also keep the
 * aggregate as an inline snapshot (so the save that starts the stream writes a document keyed by the wrapped id).
 * The fetches take the stream's `UUID` or `String` key, as in C#, or the aggregate's strong-typed id, which the facts
 * named for it pass here. The asynchronous facts wait for the daemon (the ledger names each).
 */
class StrongTypedIdentityCompliance :
    EventStoreComplianceSuite<ComplianceStrongTypedFixture>(ComplianceStrongTypedFixture::class.java) {

    private fun aPayment(vararg events: Any): UUID {
        val streamId = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(CompliancePayment::class.java, streamId, *(if (events.isEmpty()) arrayOf(PaymentRaised(BigDecimal(100))) else events))
            session.saveChanges()
        }
        return streamId
    }

    private fun anInvoice(vararg events: Any): String {
        val key = "invoice/" + UUID.randomUUID().toString().replace("-", "")
        openSession().use { session ->
            session.events.startStream(ComplianceInvoice::class.java, key, *(if (events.isEmpty()) arrayOf(InvoiceIssued("Hilda")) else events))
            session.saveChanges()
        }
        return key
    }

    // ---------- Guid-backed ----------

    @Test
    fun live_aggregation_hydrates_the_strong_typed_id() {
        val streamId = aPayment(PaymentRaised(BigDecimal(100)), PaymentSettled(BigDecimal(40)))

        val query = openSession()
        val payment = shouldNotBeNull(query.events.aggregateStream<CompliancePayment>(streamId))

        assertEquals(streamId, payment.id!!.value)
        assertEquals(0, BigDecimal(60).compareTo(payment.outstanding))
    }

    @Test
    fun an_inline_snapshot_persists_and_reads_back_by_the_strong_typed_id() {
        val streamId = aPayment(PaymentRaised(BigDecimal(100)), PaymentSettled(BigDecimal(100)))

        val session = openSession()
        val payment = shouldNotBeNull(session.events.fetchLatest<CompliancePayment>(streamId))

        assertEquals(streamId, payment.id!!.value)
        assertTrue(payment.settled)
        assertEquals(streamId, openSession().events.fetchLatest<CompliancePayment>(CompliancePaymentId(streamId))!!.id!!.value)
    }

    @Test
    fun fetch_for_writing_by_the_strong_typed_id() {
        val streamId = aPayment(PaymentRaised(BigDecimal(100)))

        for (by in listOf(streamId, CompliancePaymentId(streamId))) {
            val session = openSession()
            val stream = session.events.fetchForWriting<CompliancePayment>(by)

            val payment = shouldNotBeNull(stream.aggregate())
            assertEquals(streamId, payment.id!!.value)
            assertEquals(0, BigDecimal(100).compareTo(payment.outstanding))
            assertEquals(streamId, stream.id())
        }
    }

    @Test
    fun appending_through_a_strong_typed_write_handle_advances_the_aggregate() {
        val streamId = aPayment(PaymentRaised(BigDecimal(100)))

        openSession().use { session ->
            val stream = session.events.fetchForWriting<CompliancePayment>(CompliancePaymentId(streamId))
            stream.appendOne(PaymentSettled(BigDecimal(25)))
            session.saveChanges()
        }

        val payment = openSession().events.fetchLatest<CompliancePayment>(streamId)
        assertEquals(0, BigDecimal(75).compareTo(payment!!.outstanding))
    }

    @Test
    fun fetch_for_exclusive_writing_by_the_strong_typed_id() {
        val streamId = aPayment(PaymentRaised(BigDecimal(50)))

        openSession().use { session ->
            val stream = session.events.fetchForExclusiveWriting<CompliancePayment>(CompliancePaymentId(streamId))
            assertEquals(streamId, shouldNotBeNull(stream.aggregate()).id!!.value)

            stream.appendOne(PaymentSettled(BigDecimal(50)))
            session.saveChanges()
        }

        assertTrue(openSession().events.fetchLatest<CompliancePayment>(streamId)!!.settled)
    }

    @Test
    fun fetch_for_writing_an_unknown_strong_typed_id_yields_an_empty_handle() {
        val session = openSession()
        val stream = session.events.fetchForWriting<CompliancePayment>(CompliancePaymentId(UUID.randomUUID()))

        assertNull(stream.aggregate())
        assertEquals(0L, stream.startingVersion())
    }

    // compliance-ledger: waits daemon-core: the Async row
    @ParameterizedTest
    @EnumSource(names = ["LIVE", "INLINE"])
    fun fetch_for_writing_by_strong_typed_id_under_every_lifecycle(lifecycle: ProjectionLifecycle, liveConfiguration: ComplianceStrongTypedLiveFixture) {
        if (lifecycle == ProjectionLifecycle.LIVE) use(liveConfiguration)

        val streamId = aPayment(PaymentRaised(BigDecimal(100)), PaymentSettled(BigDecimal(40)))

        val session = openSession()
        val stream = session.events.fetchForWriting<CompliancePayment>(CompliancePaymentId(streamId))

        val fetched = shouldNotBeNull(stream.aggregate())
        assertEquals(streamId, fetched.id!!.value)
        assertEquals(0, BigDecimal(60).compareTo(fetched.outstanding))
        assertEquals(2L, stream.startingVersion())

        stream.appendOne(PaymentSettled(BigDecimal(60)))
        session.saveChanges()

        val payment = shouldNotBeNull(openSession().events.aggregateStream<CompliancePayment>(streamId))
        assertEquals(streamId, payment.id!!.value)
        assertTrue(payment.settled)
    }

    // ---------- String-backed ----------

    @Test
    fun a_string_backed_strong_typed_id_hydrates_from_a_live_fold(stringConfiguration: ComplianceStrongTypedStringFixture) {
        use(stringConfiguration)

        val key = anInvoice(InvoiceIssued("Hilda"), InvoicePaid())

        val query = openSession()
        val invoice = shouldNotBeNull(query.events.aggregateStream<ComplianceInvoice>(key))

        assertEquals(key, invoice.id!!.value)
        assertEquals("Hilda", invoice.customer)
        assertTrue(invoice.paid)
    }

    @Test
    fun a_string_backed_inline_snapshot_reads_back_by_the_strong_typed_id(stringConfiguration: ComplianceStrongTypedStringFixture) {
        use(stringConfiguration)

        val key = anInvoice(InvoiceIssued("Grace"), InvoicePaid())

        val invoice = shouldNotBeNull(openSession().events.fetchLatest<ComplianceInvoice>(ComplianceInvoiceId(key)))

        assertEquals(key, invoice.id!!.value)
        assertTrue(invoice.paid)
    }

    @Test
    fun fetch_for_writing_by_a_string_backed_strong_typed_id(stringConfiguration: ComplianceStrongTypedStringFixture) {
        use(stringConfiguration)

        val key = anInvoice(InvoiceIssued("Ada"))

        val session = openSession()
        val stream = session.events.fetchForWriting<ComplianceInvoice>(ComplianceInvoiceId(key))

        val invoice = shouldNotBeNull(stream.aggregate())
        assertEquals(key, invoice.id!!.value)
        assertEquals("Ada", invoice.customer)

        stream.appendOne(InvoicePaid())
        session.saveChanges()

        assertTrue(openSession().events.fetchLatest<ComplianceInvoice>(key)!!.paid)
    }

    @Test
    fun the_two_backings_do_not_collide_on_identity(stringConfiguration: ComplianceStrongTypedStringFixture) {
        use(stringConfiguration)

        val first = anInvoice(InvoiceIssued("First"))
        val second = anInvoice(InvoiceIssued("Second"))

        val session = openSession()

        assertEquals("First", session.events.fetchLatest<ComplianceInvoice>(first)!!.customer)
        assertEquals("Second", session.events.fetchLatest<ComplianceInvoice>(second)!!.customer)
    }
}
