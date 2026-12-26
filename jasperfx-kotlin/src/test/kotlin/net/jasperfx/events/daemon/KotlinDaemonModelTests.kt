package net.jasperfx.events.daemon

import net.jasperfx.events.EventRegistry
import net.jasperfx.events.upcast
import net.jasperfx.events.upcastJson
import net.jasperfx.events.upcastTransformation
import net.jasperfx.events.upcasting.UpcastPayload
import net.jasperfx.projections.AsyncOptions
import net.jasperfx.projections.ShardName
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

data class SeatReservedV1(val seat: String)

data class SeatReserved(val seat: String, val section: String)

/** Issue #29: the daemon's model and the upcasting registry as Kotlin reads them. */
class KotlinDaemonModelTests {
    private val storedBody = object : UpcastPayload {
        override fun <T : Any?> `as`(type: Class<T>): T = type.cast(SeatReservedV1("12A"))

        override fun json(): String = """{"seat":"12A"}"""
    }

    @Test
    fun settings_read_as_a_builder() {
        val settings = DaemonSettings().apply {
            asyncMode(DaemonMode.SOLO)
            fastPollingTime(Duration.ofMillis(100))
        }

        assertEquals(DaemonMode.SOLO, settings.asyncMode())
        assertEquals(Duration.ofMillis(100), settings.fastPollingTime())

        val options = AsyncOptions().batchSize(100).subscribeFromSequence(50)
        assertEquals(200, options.maximumHopperSize())
        assertFalse(options.startsFromPriorVersionMark())
    }

    @Test
    fun shard_names_and_failures() {
        val name = ShardName.compose("Seats", ShardName.ALL, "acme")
        assertEquals("Seats:All:acme", name.identity())
        assertEquals(name, ShardName.tryParse("Seats:All:acme"))

        val transientFailures = TransientFailures().addClassifier { if (it is IllegalMonitorStateException) true else null }
        assertTrue(transientFailures.isTransient(IllegalMonitorStateException()))
        assertFalse(transientFailures.isTransient(IllegalStateException()))
    }

    @Test
    fun upcasts_take_their_classes_from_the_type_arguments() {
        val registry = EventRegistry()
        registry.upcasters()
            .upcast<SeatReservedV1, SeatReserved> { SeatReserved(it.seat, "front") }
            .upcastJson<SeatReserved>("seat_reserved_v0") { json -> SeatReserved("12A", if ("seat" in json) "legacy" else "?") }

        assertEquals(SeatReserved("12A", "front"), registry.upcasters().findTransformation("seat_reserved_v1")!!.upcast(storedBody))
        assertEquals(SeatReserved("12A", "legacy"), registry.upcasters().findTransformation("seat_reserved_v0")!!.upcast(storedBody))

        val transformation = upcastTransformation<SeatReservedV1, SeatReserved> { SeatReserved(it.seat, "rear") }
        assertEquals("seat_reserved_v1", transformation.eventTypeName())
        assertEquals(SeatReserved::class.java, transformation.eventType())
    }
}
