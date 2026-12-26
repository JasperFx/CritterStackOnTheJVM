package net.jasperfx.marten.events

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** Marten's `InvoiceCreated` and `LineItemAdded`. */
class InvoiceCreated(var invoiceNumber: Int = 0)
class LineItemAdded(var price: BigDecimal = BigDecimal.ZERO, var vat: BigDecimal = BigDecimal.ZERO, var description: String = "")

/** Marten's `AggregateBase`: an aggregate that keeps the events it has not stored yet. */
abstract class AggregateBase {
    var id: String = ""
        protected set
    var version: Long = 0
    private val uncommittedEvents = ArrayList<Any>()

    fun uncommittedEvents(): List<Any> = uncommittedEvents
    fun clearUncommittedEvents() = uncommittedEvents.clear()
    protected fun addUncommittedEvent(event: Any) { uncommittedEvents.add(event) }
}

/** Marten's `Invoice`. */
class Invoice private constructor() : AggregateBase() {
    var total: BigDecimal = BigDecimal.ZERO
        private set
    private val lines = ArrayList<Triple<String, BigDecimal, BigDecimal>>()

    constructor(invoiceNumber: Int) : this() {
        require(invoiceNumber > 0) { "Invoice number needs to be positive" }
        val event = InvoiceCreated(invoiceNumber)
        apply(event)
        addUncommittedEvent(event)
    }

    fun addLine(price: BigDecimal, vat: BigDecimal, description: String) {
        require(description.isNotEmpty()) { "Description cannot be empty" }
        val event = LineItemAdded(price, vat, description)
        apply(event)
        addUncommittedEvent(event)
    }

    override fun toString(): String =
        lines.joinToString("\n") { "${it.first}: ${it.second.stripTrailingZeros().toPlainString()} (${it.third.stripTrailingZeros().toPlainString()}% VAT)" } +
            "\nTotal: ${total.stripTrailingZeros().toPlainString()}"

    fun apply(event: InvoiceCreated) {
        id = event.invoiceNumber.toString()
        version++
    }

    fun apply(event: LineItemAdded) {
        val price = event.price.multiply(BigDecimal.ONE.add(event.vat.divide(BigDecimal(100))))
        total = total.add(price)
        lines.add(Triple(event.description, price, event.vat))
        version++
    }

    companion object {
        /** What Marten builds through the private constructor: an invoice with no events applied. */
        fun empty(): Invoice = Invoice()
    }
}

/** The explicit `evolve` of [Invoice]: its own `apply` methods, on an invoice built with no events. */
class InvoiceProjection : SingleStreamProjection<Invoice, String, Any>() {
    override fun evolve(snapshot: Invoice?, id: String, event: EventEnvelope<out Any>): Invoice? {
        val invoice = snapshot ?: Invoice.empty()
        when (val data = event.data()) {
            is InvoiceCreated -> invoice.apply(data)
            is LineItemAdded -> invoice.apply(data)
        }
        return invoice
    }
}

/** Marten's `AggregateRepository`: it appends an aggregate's new events, expecting the version the aggregate is at. */
class AggregateRepository(private val store: DocumentStore) {
    private fun serializable(): SessionOptions = SessionOptions.builder().isolationLevel(IsolationLevel.SERIALIZABLE).build()

    fun store(aggregate: AggregateBase) {
        store.lightweightSession(serializable()).use { session ->
            // the aggregate's version is the version the stream is to be at once these events are stored
            session.events.appendExpectingVersion(aggregate.id, aggregate.version, aggregate.uncommittedEvents().toList())
            session.saveChanges()
        }
        aggregate.clearUncommittedEvents()
    }

    fun load(id: String, version: Long? = null): Invoice = store.lightweightSession(serializable()).use { session ->
        session.events.aggregateStream(Invoice::class.java, id, version ?: 0) ?: throw IllegalStateException("No aggregate by id $id.")
    }
}

/**
 * An aggregate and a repository over the event store (#43), in the schema `events_aggregate_repository`: Marten
 * 10.7.0's `ScenarioAggregateAndRepository`, by name.
 */
class ScenarioAggregateAndRepositoryTests : OneOffConfigurationsContext("events_aggregate_repository") {
    private fun theStore(): DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        options.projections { it.add(InvoiceProjection(), ProjectionLifecycle.LIVE) }
    }

    private fun createInvoice(): Invoice {
        val invoice = Invoice(42)
        invoice.addLine(BigDecimal(100), BigDecimal(24), "Joo Janta 200 Super-Chromatic Peril Sensitive Sunglasses")
        invoice.addLine(BigDecimal(200), BigDecimal(16), "Happy Vertical People Transporter")
        return invoice
    }

    // =========== Marten: EventSourcingTests/ScenarioAggregateAndRepository.cs

    @Test
    fun CanStoreAndHydrateAggregate() {
        val invoice = createInvoice()
        val repository = AggregateRepository(theStore())
        repository.store(invoice)

        val invoiceFromRepository = repository.load(invoice.id)

        assertEquals(invoice.toString(), invoiceFromRepository.toString())
        assertEquals(0, invoice.total.compareTo(invoiceFromRepository.total))
    }

    @Test
    fun CanStoreAndHydrateAggregatePreviousVersion() {
        val repository = AggregateRepository(theStore())
        val invoice = createInvoice()
        repository.store(invoice)

        val invoiceFromRepository = repository.load(invoice.id, 2)

        assertEquals(0, BigDecimal(124).compareTo(invoiceFromRepository.total))
    }

    @Test
    fun CanGuardVersion() {
        val repository = AggregateRepository(theStore())
        val invoice = createInvoice()
        val invoiceWithSameIdentity = createInvoice()

        repository.store(invoice)

        assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { repository.store(invoiceWithSameIdentity) }
    }

    @Test
    fun CanRetrieveVersion() {
        val repository = AggregateRepository(theStore())
        val invoice = createInvoice()
        assertEquals(3L, invoice.version)
        repository.store(invoice)

        // Assert version was incremented properly
        var invoiceFromRepository = repository.load(invoice.id)
        assertEquals(3L, invoiceFromRepository.version)

        // Update aggregate
        invoiceFromRepository.addLine(BigDecimal(100), BigDecimal(23), "Some nice product with 23% VAT")
        repository.store(invoiceFromRepository)

        // Assert version was incremented properly
        invoiceFromRepository = repository.load(invoice.id)
        assertEquals(4L, invoiceFromRepository.version)
    }
}
