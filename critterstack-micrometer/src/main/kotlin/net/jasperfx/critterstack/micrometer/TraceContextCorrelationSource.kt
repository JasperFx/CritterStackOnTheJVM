package net.jasperfx.critterstack.micrometer

import io.micrometer.tracing.TraceContext
import io.micrometer.tracing.Tracer
import net.jasperfx.marten.CorrelationSource

/**
 * Starts every session with the ids of the current trace, so distributed tracing reaches the appended events with no
 * application code. The trace id is the correlation id, and the current span's parent the causation id, in the form Marten
 * stores: the W3C `traceparent` of the parent, `00-<trace id>-<parent span id>-<flags>`. Marten reads the two from
 * `Activity.Current` (`RootId` and `ParentId`). Set it with `StoreOptions.Builder.correlationSource(...)`; the
 * events keep them where the store has the columns (`events(e -> e.correlationIdEnabled(true).causationIdEnabled(true))`).
 *
 * The flags are the parent's in .NET, `01` when it is sampled. Micrometer Tracing does not say the parent's, so these are
 * the current span's: the same wherever the sampler follows the parent's decision.
 *
 * With no current span both are null, and a span with no parent gives no causation id. A value set on the session
 * wins. Needs Micrometer Tracing, which is an optional dependency of this module.
 */
class TraceContextCorrelationSource(private val tracer: Tracer) : CorrelationSource {
    override fun correlationId(): String? = current()?.traceId()?.ifEmpty { null }

    override fun causationId(): String? {
        val context = current() ?: return null
        val parent = context.parentId()?.ifEmpty { null } ?: return null
        // Brave may be set to 64-bit trace ids; the W3C form has 32 digits
        return "00-" + context.traceId().padStart(32, '0') + "-" + parent + if (context.sampled() == true) "-01" else "-00"
    }

    private fun current(): TraceContext? = tracer.currentSpan()?.context()

    override fun toString(): String = "TraceContextCorrelationSource"
}
