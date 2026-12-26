package net.jasperfx.critterstack.micrometer

import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

data class MeteredStarted(val name: String)
data class MeteredStepped(val step: Int)

/** `marten.event.append` on a real store: Marten's `MartenCommitMetrics`, which has no test of its values in Marten 10.7.0. */
class EventAppendMetricsTests : OneOffConfigurationsContext("micrometer_event_append") {
    private val meters = SimpleMeterRegistry()

    private fun counted(): Map<String, Double> =
        meters.find(EventAppendMetrics.EVENT_APPEND).counters().associate { it.id.getTag("event.type")!! to it.count() }

    private fun StoreOptions.Builder.metered() = listener(EventAppendMetrics(meters))

    @Test
    fun one_count_for_each_event_of_a_committed_save_by_its_type_name() {
        storeOptions { it.metered() }
        val first = UUID.randomUUID()
        session.events.startStream(first, MeteredStarted("a"), MeteredStepped(1), MeteredStepped(2), MeteredStarted("b"))
        session.events.startStream(UUID.randomUUID(), MeteredStarted("c"))
        session.saveChanges()
        assertEquals(mapOf("metered_started" to 3.0, "metered_stepped" to 2.0), counted())

        session.events.append(first, MeteredStepped(3))
        session.saveChanges()
        assertEquals(mapOf("metered_started" to 3.0, "metered_stepped" to 3.0), counted())
    }

    @Test
    fun the_meter_has_martens_name_and_unit_and_the_event_type_is_its_only_tag() {
        storeOptions { it.metered() }
        session.events.startStream(UUID.randomUUID(), MeteredStarted("a"))
        session.saveChanges()

        val id = meters.meters.single().id
        assertEquals("marten.event.append", id.name)
        assertEquals("events", id.baseUnit)
        assertEquals(Meter.Type.COUNTER, id.type)
        assertEquals(listOf("event.type"), id.tags.map { it.key })
    }

    @Test
    fun a_tenant_is_never_a_tag() {
        storeOptions { it.metered().events { e -> e.tenancyStyle(net.jasperfx.events.TenancyStyle.CONJOINED) } }
        for (tenant in listOf("blue", "green")) store.lightweightSession(SessionOptions.forTenant(tenant)).use {
            it.events.startStream(UUID.randomUUID(), MeteredStarted("a"))
            it.saveChanges()
        }
        assertEquals(mapOf("metered_started" to 2.0), counted())
    }

    @Test
    fun a_failed_save_counts_nothing() {
        storeOptions { it.metered() }
        val stream = UUID.randomUUID()
        session.events.startStream(stream, MeteredStarted("a"))
        session.saveChanges()

        store.lightweightSession().use { second ->
            second.events.startStream(stream, MeteredStarted("again"))
            assertThrows(RuntimeException::class.java) { second.saveChanges() }
        }
        assertEquals(mapOf("metered_started" to 1.0), counted())
    }

    @Test
    fun a_registry_that_throws_does_not_fail_a_save_that_is_committed() {
        meters.config().meterFilter(object : MeterFilter {
            override fun map(id: Meter.Id): Meter.Id = throw IllegalStateException("a filter of the application's")
        })
        storeOptions { it.metered() }
        val stream = UUID.randomUUID()
        session.events.startStream(stream, MeteredStarted("a"))
        session.saveChanges()
        assertEquals(1, session.events.fetchStream(stream).size)
    }

    /** Spring Boot's registry is a composite, and empty until the application has an exporter. */
    @Test
    fun a_composite_counts_from_the_moment_a_registry_joins_it() {
        val composite = CompositeMeterRegistry()
        storeOptions { it.listener(EventAppendMetrics(composite)) }
        session.events.startStream(UUID.randomUUID(), MeteredStarted("a"))
        session.saveChanges()
        assertTrue(composite.meters.isEmpty())

        composite.add(meters)
        session.events.startStream(UUID.randomUUID(), MeteredStarted("b"))
        session.saveChanges()
        assertEquals(mapOf("metered_started" to 1.0), counted())
    }
}
