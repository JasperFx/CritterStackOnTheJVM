package net.jasperfx.critterstack.micrometer

import io.micrometer.tracing.TraceContext
import io.micrometer.tracing.Tracer
import net.jasperfx.marten.CorrelationSource

/**
 * Starts every session with the ids of the current trace, so distributed tracing reaches the appended events with no
 * application code: the trace id is the correlation id and the parent span id the causation id. Marten reads the same
 * two from `Activity.Current` (`RootId` and `ParentId`). Set it with `StoreOptions.Builder.correlationSource(...)`; the
 * events keep them where the store has the columns (`events(e -> e.correlationIdEnabled(true).causationIdEnabled(true))`).
 *
 * With no current span both are null, and a span with no parent gives no causation id. A value set on the session
 * wins. Needs Micrometer Tracing, which is an optional dependency of this module.
 */
class TraceContextCorrelationSource(private val tracer: Tracer) : CorrelationSource {
    override fun correlationId(): String? = current()?.traceId()?.ifEmpty { null }

    override fun causationId(): String? = current()?.parentId()?.ifEmpty { null }

    private fun current(): TraceContext? = tracer.currentSpan()?.context()

    override fun toString(): String = "TraceContextCorrelationSource"
}
