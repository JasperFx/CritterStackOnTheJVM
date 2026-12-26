package net.jasperfx.marten.compliance

import net.jasperfx.marten.BatchResult
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.events.BatchEvents

/** How a fact fetches: JasperFx.Events.ComplianceTests' `FetchStyle`, a call on the session or an item of a batch. */
enum class FetchStyle { DIRECT, BATCHED }

/** Run one item in a batch of its own and hand back its answer. */
internal fun <T> QuerySession.batched(item: (BatchEvents) -> BatchResult<T>): T {
    val batch = createBatchQuery()
    val result = item(batch.events)
    batch.execute()
    return result.get()
}
