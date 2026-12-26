package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreSerializer
import org.springframework.core.ResolvableType
import org.springframework.core.ResolvableTypeProvider
import org.springframework.modulith.events.core.EventSerializer
import org.springframework.util.ClassUtils
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JacksonModule
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.StdSerializer
import java.time.Instant
import java.util.UUID

/**
 * Modulith's [EventSerializer] on the store's JSON (#13): publications are written as the store writes events, by one
 * mapper. Modulith's own builds a new mapper for every publication where the context has no `JsonMapper` bean.
 *
 * It is also what writes and reads an event with its metadata (`EventEnvelope`, the JVM's `IEvent<T>`): an object of the
 * metadata by the names of `EventEnvelope`'s accessors, with the event's own JSON as `data`. A version or a sequence
 * nobody knew when the publication was written is left out. An event read back asks the [store] for it, by the event's
 * id, the first time `version()` or `sequence()` is called. Modulith's own serializers do not know the type.
 *
 * [modules] are added to the store's: the `JacksonModule` beans of the context, as Modulith's own serializer takes
 * them. The mapper belongs to this object, so they change nothing the store writes.
 *
 * It reads what Modulith's default serializer wrote, but for a `Duration` (`PT1H30M` there, .NET's `01:30:00` here).
 */
class StoreEventSerializer @JvmOverloads constructor(store: DocumentStore, modules: Collection<JacksonModule> = emptyList()) : EventSerializer {
    private val json: StoreSerializer = store.serializer.withModules(modules + envelopes(store))

    override fun serialize(event: Any): Any = json.toJson(event)

    override fun <T : Any> deserialize(serialized: Any, type: Class<T>): T = json.fromJson(serialized.toString(), type)

    private companion object {
        @Suppress("UNCHECKED_CAST")
        fun envelopes(store: DocumentStore): JacksonModule {
            val reader = EnvelopeReader(store)
            return SimpleModule("critterstack-event-envelope")
                .addSerializer(EventEnvelope::class.java, EnvelopeWriter())
                .addDeserializer(EventEnvelope::class.java, reader as StdDeserializer<EventEnvelope<*>>)
                .addDeserializer(Event::class.java, reader)
        }
    }
}

private class EnvelopeWriter : StdSerializer<EventEnvelope<*>>(EventEnvelope::class.java) {
    override fun serialize(event: EventEnvelope<*>, gen: JsonGenerator, ctxt: SerializationContext) {
        val data: Any = event.data()!!
        gen.writeStartObject()
        gen.write("id", event.id())
        gen.write("eventTypeName", event.eventTypeName())
        gen.write("javaTypeName", data.javaClass.name) // ahead of the data, whose class it is
        gen.write("streamId", event.streamId())
        gen.write("streamKey", event.streamKey())
        if (event.version() > 0) gen.writeNumberProperty("version", event.version())
        if (event.sequence() > 0) gen.writeNumberProperty("sequence", event.sequence())
        gen.write("timestamp", event.timestamp())
        gen.write("tenantId", event.tenantId())
        gen.write("causationId", event.causationId())
        gen.write("correlationId", event.correlationId())
        gen.write("userName", event.userName())
        gen.write("headers", event.headers())
        gen.write("aggregateTypeName", event.aggregateTypeName())
        gen.write("data", data)
        gen.writeEndObject()
    }

    private fun JsonGenerator.write(name: String, value: Any?) { if (value != null) writePOJOProperty(name, value) }
}

private class EnvelopeReader(private val store: DocumentStore) : StdDeserializer<Event<*>>(Event::class.java) {
    @Suppress("UNCHECKED_CAST")
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Event<*> {
        val event = PublishedEvent(store)
        while (p.nextToken() == JsonToken.PROPERTY_NAME) {
            val name = p.currentName()
            p.nextToken()
            when (name) {
                "id" -> event.id(ctxt.readValue(p, UUID::class.java))
                "eventTypeName" -> event.eventTypeName(p.string)
                "javaTypeName" -> event.javaTypeName(p.string)
                "streamId" -> event.streamId(ctxt.readValue(p, UUID::class.java))
                "streamKey" -> event.streamKey(p.string)
                "version" -> event.version(p.longValue)
                "sequence" -> event.sequence(p.longValue)
                "timestamp" -> event.timestamp(ctxt.readValue(p, Instant::class.java))
                "tenantId" -> event.tenantId(p.string)
                "causationId" -> event.causationId(p.string)
                "correlationId" -> event.correlationId(p.string)
                "userName" -> event.userName(p.string)
                "headers" -> event.headers(ctxt.readValue(p, LinkedHashMap::class.java) as Map<String, Any?>)
                "aggregateTypeName" -> event.aggregateTypeName(p.string)
                "data" -> {
                    val type = event.javaTypeName() ?: return ctxt.reportInputMismatch(this, "The event has no javaTypeName ahead of its data")
                    // without initializing it, as Modulith resolves a publication's own type
                    event.data(ctxt.readValue(p, ClassUtils.forName(type, ClassUtils.getDefaultClassLoader())))
                }
                else -> p.skipChildren()
            }
        }
        if (event.data() === PublishedEvent.NO_DATA) return ctxt.reportInputMismatch(this, "The event has no data")
        return event
    }
}

/**
 * An event read back from its publication. It names its own type argument, or a listener of `EventEnvelope<OrderPlaced>`
 * would be passed over, without an error, when the publication is submitted again.
 *
 * What was not known when it was published, its sequence and perhaps its version, is read from the store the first time
 * it is asked for: one round trip on a connection of its own, at most once for each event, with or without a transaction
 * of the caller's. Not when the publication is read, because Modulith reads those nobody is told of too: to filter
 * them, and to log what is unfinished while the application closes, when the store may be closed already.
 */
internal class PublishedEvent(private val store: DocumentStore) : Event<Any>(NO_DATA), ResolvableTypeProvider {
    override fun getResolvableType(): ResolvableType = ResolvableType.forClassWithGenerics(Event::class.java, data().javaClass)

    private val stored: EventEnvelope<*>? by lazy { store.querySession(tenantId()).use { it.events.load(id()) } }

    private fun stored(): EventEnvelope<*> = checkNotNull(stored) { "The event ${id()} is not in the store, so its version and its sequence are not known" }

    override fun version(): Long = super.version().let { if (it != 0L) it else stored().version() }

    override fun sequence(): Long = super.sequence().let { if (it != 0L) it else stored().sequence() }

    // Event's own would read the position
    override fun toString(): String = "PublishedEvent{${eventTypeName()}, id=${id()}, stream=${streamKey() ?: streamId()}}"

    companion object { val NO_DATA = Any() }
}
