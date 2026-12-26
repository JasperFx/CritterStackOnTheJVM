package net.jasperfx.critterstack.micrometer

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import net.jasperfx.marten.ChangeSet
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener

/**
 * Marten's `marten.event.append` counter: one count for each event a committed save appended, tagged `event.type` with
 * the event's type name (the `type` column's alias, so both runtimes count one event under one value) and `tenant.id`
 * with the event's own tenant, `*DEFAULT*` where nobody named one. Marten's `MartenCommitMetrics`, a listener as there:
 * `StoreOptions.Builder.listener(...)`.
 *
 * **The only metric of this module that names a tenant.** It is a time series for each tenant and event type: an
 * application with many tenants drops the tag with a `MeterFilter` on its registry (`docs/micrometer/README.md`).
 *
 * The events are durable when this runs, so a registry that throws is logged and fails nothing.
 */
class EventAppendMetrics(private val meters: MeterRegistry) : DocumentSessionListener {
    private val counters: Meter.MeterProvider<Counter> =
        Counter.builder(EVENT_APPEND).baseUnit("events").withRegistry(meters)

    override fun afterCommit(session: DocumentSession, commit: ChangeSet) {
        // A composite with no registry in it drops every count: Spring Boot's, until an exporter is there
        if (meters is CompositeMeterRegistry && meters.registries.isEmpty()) return
        val streams = commit.streams()
        if (streams.isEmpty()) return
        try {
            // neighbours of one type and one tenant are one increment
            var type: String? = null
            var tenant: String? = null
            var count = 0
            for (stream in streams) {
                for (event in stream.events()) {
                    if (event.eventTypeName() != type || event.tenantId() != tenant) {
                        count(type, tenant, count)
                        type = event.eventTypeName()
                        tenant = event.tenantId()
                        count = 0
                    }
                    count++
                }
            }
            count(type, tenant, count)
        } catch (e: RuntimeException) {
            System.getLogger(EventAppendMetrics::class.java.name).log(System.Logger.Level.ERROR, "Failed to record a commit metric", e)
        }
    }

    private fun count(type: String?, tenant: String?, count: Int) {
        if (type != null && tenant != null) counters.withTags("event.type", type, "tenant.id", tenant).increment(count.toDouble())
    }

    companion object {
        /** Marten's name. */
        const val EVENT_APPEND: String = "marten.event.append"
    }
}
