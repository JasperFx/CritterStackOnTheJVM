package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.aggregateStream
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
 * The two facts here fold a stream live and find the wrapped id on the aggregate, on stores that also keep the
 * aggregate as an inline snapshot (so the save that starts the stream writes a document keyed by the wrapped id).
 * The facts on `fetchLatest` and on the fetch for writing by the strong-typed id, and the asynchronous ones, wait
 * for their nodes (the ledger names each).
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
}
