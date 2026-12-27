package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.ResolvableType
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.StdSerializer
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** #13: Modulith's publications through the store's JSON, and rows Modulith's own serializer wrote before. */
class StoreEventSerializerTests {
    enum class Stage { DRAFT, SENT }

    /** Not a data class with a Kotlin constructor, so that Modulith's default mapper, which has no Kotlin module, reads it too. */
    class Shipped {
        @JvmField var id: UUID? = null
        @JvmField var stage: Stage = Stage.DRAFT
        @JvmField var weight: Double = 0.0
        @JvmField var price: BigDecimal? = null
        @JvmField var at: Instant? = null
        @JvmField var offset: OffsetDateTime? = null
        @JvmField var local: LocalDateTime? = null
        @JvmField var day: LocalDate? = null
        @JvmField var time: LocalTime? = null
        @JvmField var lines: List<String> = emptyList()
        @JvmField var counts: Map<String, Int> = emptyMap()
        @JvmField var nothing: String? = null
        @JvmField var took: Duration? = null

        fun values(): List<Any?> = listOf(id, stage, weight, price, at, offset, local, day, time, lines, counts, nothing, took)
    }

    private fun shipped(took: Duration?) = Shipped().also {
        it.id = UUID.randomUUID(); it.stage = Stage.SENT; it.weight = 3.0; it.price = BigDecimal("12.50")
        it.at = Instant.parse("2026-12-26T10:15:30.1234567Z"); it.offset = OffsetDateTime.of(2026, 12, 26, 10, 15, 30, 0, ZoneOffset.ofHours(2))
        it.local = LocalDateTime.of(2026, 12, 26, 10, 15); it.day = LocalDate.of(2026, 12, 26); it.time = LocalTime.of(10, 15, 30)
        it.lines = listOf("a", "b"); it.counts = mapOf("x" to 1); it.took = took
    }

    private val documentStore = PipelineStore.pipeline(Db.dataSource(maxPool = 1)).store
    private val store = documentStore.serializer
    private val serializer = StoreEventSerializer(documentStore)

    /** As Modulith 2.2 builds its default mapper. */
    private val modulithDefault = JsonMapper.builder().disable(SerializationFeature.FAIL_ON_EMPTY_BEANS).build()

    @Test
    fun what_it_writes_it_reads_and_it_writes_as_the_store_does() {
        val event = shipped(Duration.ofMinutes(90))
        val text = serializer.serialize(event)
        assertEquals(store.toJson(event), text)
        assertEquals(event.values(), serializer.deserialize(text, Shipped::class.java).values())
    }

    private fun metadata(e: EventEnvelope<*>) = listOf(e.id(), e.eventTypeName(), e.streamId(), e.streamKey(), e.version(), e.sequence(), e.timestamp(), e.tenantId(),
        e.causationId(), e.correlationId(), e.userName(), e.headers(), e.aggregateTypeName(), e.eventType())

    @Test
    fun an_event_is_written_and_read_with_its_metadata() {
        val data = shipped(Duration.ofMinutes(90))
        val event = Event.of(data).eventTypeName("shipped").streamKey("order/7").version(3).sequence(41).timestamp(Instant.parse("2026-12-26T10:15:30.123456Z"))
            .tenantId("acme").causationId("cause").correlationId("trace").userName("it's \"me\"").withHeader("region", "north").withHeader("team", "a").aggregateTypeName("order")
        val text = serializer.serialize(event) as String
        assertTrue(text.endsWith("\"data\":" + store.toJson(data) + "}"), text)

        val read = serializer.deserialize(text, Event::class.java)
        assertEquals(metadata(event), metadata(read))
        assertEquals(data.values(), (read.data() as Shipped).values())
        assertEquals("EventEnvelope<Shipped>", ResolvableType.forInstance(read).`as`(EventEnvelope::class.java).let { "EventEnvelope<" + it.getGeneric(0).resolve()!!.simpleName + ">" })

        // what is not known is left out, and by the interface it reads too
        val bare = Event.of(data).streamId(UUID.randomUUID())
        assertFalse((serializer.serialize(bare) as String).contains(Regex("version|sequence|streamKey|headers|causationId")))
        assertEquals(bare.streamId(), serializer.deserialize(serializer.serialize(bare), EventEnvelope::class.java).streamId())
    }

    @Test
    fun an_event_whose_class_is_gone_or_named_too_late_is_refused() {
        val text = serializer.serialize(Event.of(shipped(null)).streamId(UUID.randomUUID())) as String
        assertThrows(Exception::class.java) { serializer.deserialize(text.replace("\$Shipped", "\$Gone"), Event::class.java) }
        for (broken in listOf("""{"data":{}}""", """{"streamKey":"a"}""")) assertThrows(JacksonException::class.java) { serializer.deserialize(broken, Event::class.java) }
    }

    @Test
    fun rows_of_modulith_s_default_serializer_are_read_but_for_a_duration() {
        val event = shipped(null)
        assertEquals(event.values(), serializer.deserialize(modulithDefault.writeValueAsString(event), Shipped::class.java).values())

        val timed = modulithDefault.writeValueAsString(shipped(Duration.ofMinutes(90)))
        assertTrue(timed.contains("\"took\":\"PT1H30M\""), timed)
        assertThrows(JacksonException::class.java) { serializer.deserialize(timed, Shipped::class.java) }
    }

    /** A type the application does not own: no accessors, and written only with a module. */
    class Money(@JvmField val cents: Long)
    class Paid { @JvmField var amount: Money? = null }

    @Test
    fun modules_are_added_for_publications_and_leave_the_store_as_it_is() {
        val money = SimpleModule("money")
            .addSerializer(Money::class.java, object : StdSerializer<Money>(Money::class.java) {
                override fun serialize(value: Money, gen: JsonGenerator, ctxt: SerializationContext) { gen.writeString("${value.cents} cents") }
            })
            .addDeserializer(Money::class.java, object : StdDeserializer<Money>(Money::class.java) {
                override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Money = Money(p.string.substringBefore(' ').toLong())
            })
        val event = Paid().also { it.amount = Money(1250) }
        val before = store.toJson(event)
        val withModule = StoreEventSerializer(documentStore, listOf(money))
        assertEquals("""{"amount":"1250 cents"}""", withModule.serialize(event))
        assertEquals(1250, withModule.deserialize(withModule.serialize(event), Paid::class.java).amount!!.cents)
        assertEquals(before, store.toJson(event))
    }
}
