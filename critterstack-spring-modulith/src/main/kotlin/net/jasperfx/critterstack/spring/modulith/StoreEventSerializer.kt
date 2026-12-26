package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.marten.StoreSerializer
import org.springframework.modulith.events.core.EventSerializer
import tools.jackson.databind.JacksonModule

/**
 * Modulith's [EventSerializer] on the store's JSON (#13): publications are written as the store writes events, by one
 * mapper. Modulith's own builds a new mapper for every publication where the context has no `JsonMapper` bean.
 *
 * [modules] are added to the store's: the `JacksonModule` beans of the context, as Modulith's own serializer takes
 * them. The mapper belongs to this object, so they change nothing the store writes.
 *
 * It reads what Modulith's default serializer wrote, but for a `Duration` (`PT1H30M` there, .NET's `01:30:00` here).
 */
class StoreEventSerializer @JvmOverloads constructor(store: StoreSerializer, modules: Collection<JacksonModule> = emptyList()) : EventSerializer {
    private val json: StoreSerializer = store.withModules(modules)

    override fun serialize(event: Any): Any = json.toJson(event)

    override fun <T : Any> deserialize(serialized: Any, type: Class<T>): T = json.fromJson(serialized.toString(), type)
}
