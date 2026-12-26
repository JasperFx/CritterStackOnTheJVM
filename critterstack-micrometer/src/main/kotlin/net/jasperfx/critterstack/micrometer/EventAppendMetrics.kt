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
 * the event's type name (the `type` column's alias, so both runtimes count one event under one value). Marten's
 * `MartenCommitMetrics`, a listener as there: `StoreOptions.Builder.listener(...)`.
 *
 * Marten also tags the tenant (`tenant.id`). A tenant id is stored data with no bound, so it is no tag here.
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
            for (stream in streams) {
                // neighbours of one type are one increment
                var type: String? = null
                var count = 0
                for (event in stream.events()) {
                    val name = event.eventTypeName()
                    if (name != type) {
                        count(type, count)
                        type = name
                        count = 0
                    }
                    count++
                }
                count(type, count)
            }
        } catch (e: RuntimeException) {
            System.getLogger(EventAppendMetrics::class.java.name).log(System.Logger.Level.ERROR, "Failed to record a commit metric", e)
        }
    }

    private fun count(type: String?, count: Int) {
        if (type != null) counters.withTag("event.type", type).increment(count.toDouble())
    }

    companion object {
        /** Marten's name. */
        const val EVENT_APPEND: String = "marten.event.append"
    }
}
