package subjects

import critterstack.projections.EventEnvelope
import critterstack.projections.SingleStreamProjection
import java.util.UUID

/** Benchmark subject: a mutable aggregate, so dispatch itself is the only possible allocation. */
class Meter {
    var id: UUID? = null
    var count = 0L
    var total = 0L
    fun apply(e: Deposited) { count++; total += e.amount }
    fun apply(e: Withdrawn) { count++; total -= e.amount }
    fun apply(e: Noted, meta: EventEnvelope<*>) { count++; total += meta.version() }
    fun shouldDelete(e: Closed): Boolean = false
}

/** The same dispatch written by hand: what the generated evolver should match. */
object HandWrittenMeter {
    fun evolve(snapshot: Meter?, event: EventEnvelope<*>): Meter? {
        val data = event.data()
        if (data is Closed && snapshot != null && snapshot.shouldDelete(data)) return null
        val s = snapshot ?: Meter()
        when (data) {
            is Deposited -> s.apply(data)
            is Withdrawn -> s.apply(data)
            is Noted -> s.apply(data, event)
            else -> {}
        }
        return s
    }
}

/** The Java path's shape, from Kotlin: an explicit evolve over the sealed type, through the Explicit adapter. */
class ExplicitMeterProjection : SingleStreamProjection<Meter, UUID, Any>() {
    override fun evolve(snapshot: Meter?, id: UUID?, event: EventEnvelope<out Any>): Meter? {
        val s = snapshot ?: Meter()
        when (val d = event.data()) {
            is Deposited -> s.apply(d)
            is Withdrawn -> s.apply(d)
            is Noted -> s.apply(d, event)
        }
        return s
    }
}
