package subjects

import critterstack.projections.Aggregate
import critterstack.projections.EventEnvelope
import critterstack.projections.ProjectionSession
import critterstack.projections.SingleStreamProjection
import java.util.UUID

sealed interface BankEvent
data class Opened(val owner: String) : BankEvent
data class Deposited(val amount: Long) : BankEvent
data class Withdrawn(val amount: Long) : BankEvent
data object Closed : BankEvent
data class Noted(val text: String)

/** Self-aggregating, immutable: static create in the companion, apply returning a new instance, shouldDelete. */
@Aggregate
data class Account(val id: UUID, val owner: String, val balance: Long = 0, val events: Int = 1) {
    fun apply(e: Deposited): Account = copy(balance = balance + e.amount, events = events + 1)
    fun apply(e: Withdrawn): Account = copy(balance = balance - e.amount, events = events + 1)
    fun shouldDelete(e: Closed): Boolean = balance == 0L

    companion object {
        fun create(e: EventEnvelope<Opened>): Account = Account(e.streamId(), e.data().owner)
    }
}

/** Self-aggregating, mutable, with a no-arg constructor: an apply-only first event builds it. */
class Tally {
    var id: UUID? = null
    var count = 0
    var total = 0L
    fun apply(e: Deposited) { count++; total += e.amount }
    fun apply(e: Withdrawn, meta: EventEnvelope<*>) { count++; total -= e.amount; id = meta.streamId() }
}

/** A projection: methods on the projection instance, aggregate as a parameter, and an unconditional delete. */
data class Summary(val owner: String, val deposits: Int = 0)

@critterstack.projections.DeleteOn(Closed::class)
class SummaryProjection(private val prefix: String) : SingleStreamProjection<Summary, UUID, BankEvent>() {
    fun create(e: Opened): Summary = Summary(prefix + e.owner)
    fun apply(e: Deposited, s: Summary): Summary = s.copy(deposits = s.deposits + 1)
}

/** Async: a suspend apply that reads through the session makes the generated evolver a SuspendEvolver. */
data class Enriched(val id: UUID, val owner: String, val note: String = "")

class EnrichedProjection : SingleStreamProjection<Enriched, UUID, Any>() {
    fun create(e: EventEnvelope<Opened>): Enriched = Enriched(e.streamId(), e.data().owner)
    suspend fun apply(e: Noted, current: Enriched, session: ProjectionSession): Enriched {
        val extra = session.load(String::class.java, e.text) ?: ""
        return current.copy(note = e.text + extra)
    }
}

/** Explicit evolve on a self-aggregating type, with a conventional apply inherited from a base class. */
abstract class WorkflowBase {
    val log = ArrayList<String>()
    fun apply(e: Deposited) { log += "base:${e.amount}" }
}

class Workflow : WorkflowBase() {
    var id: UUID? = null
    fun evolve(e: BankEvent) {
        log += "evolve:${e::class.simpleName}"
    }
}
