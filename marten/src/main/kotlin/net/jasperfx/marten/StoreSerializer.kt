package net.jasperfx.marten

import net.jasperfx.marten.json.StoreMapper
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Type

/**
 * A store's JSON serializer (#31, docs/marten/JSON.md): Marten's `ISerializer`, with one implementation. Every value
 * is written in the form a Marten 10 store writes it in (numbers, dates, times, offsets, durations, nulls,
 * collections). Names are the JVM's: a member and an enum constant are stored as declared, unless the casing or an
 * annotation says otherwise, so a .NET store shares the data when both sides are set to give the same names.
 *
 * The store builds it from its [SerializationOptions] and owns the mapper inside. The mapper is not handed out, and
 * no mapper of the application's is ever used. Safe for any number of threads.
 */
class StoreSerializer internal constructor(options: SerializationOptions) {
    /** Marten's `ISerializer.EnumStorage`. */
    val enumStorage: EnumStorage = options.enumStorage

    /** Marten's `ISerializer.Casing`. */
    val casing: Casing = options.casing

    private val mapper: JsonMapper = StoreMapper.build(options)

    /** [value] as JSON text: Marten's `ToJson`. A null is the JSON `null`. */
    fun toJson(value: Any?): String = mapper.writeValueAsString(value)

    /** [value] as UTF-8 JSON. */
    fun toJsonBytes(value: Any?): ByteArray = mapper.writeValueAsBytes(value)

    /** Marten's `FromJson<T>`. Throws Jackson's `JacksonException` when the JSON does not fit [type]. */
    fun <T> fromJson(json: String, type: Class<T>): T = mapper.readValue(json, type)

    /** [fromJson] over UTF-8 bytes. */
    fun <T> fromJson(json: ByteArray, type: Class<T>): T = mapper.readValue(json, type)

    /**
     * [fromJson] with each member stored under a JSON name in [names] given the value at the same place in [values]
     * first: how the columns a load reads reach members the store cannot set, through the document's constructor.
     * [count] is how many of them are filled.
     */
    internal fun <T> fromJson(json: String, type: Class<T>, names: Array<String?>, values: Array<Any?>, count: Int): T {
        val tree = mapper.readTree(json) as tools.jackson.databind.node.ObjectNode
        for (i in 0 until count) {
            val value = values[i]
            if (value == null) tree.putNull(names[i]) else tree.set(names[i], mapper.valueToTree<tools.jackson.databind.JsonNode>(value))
        }
        return mapper.treeToValue(tree, type)
    }

    /** [fromJson] for a type with type arguments (`List<Order>`): Marten's `FromJson(Type, …)`. */
    fun fromJson(json: String, type: Type): Any? = mapper.readValue(json, mapper.constructType(type))

    /** [fromJson] over UTF-8 bytes, for a type with type arguments. */
    fun fromJson(json: ByteArray, type: Type): Any? = mapper.readValue(json, mapper.constructType(type))

    /**
     * The JSON name of every member of [type] that is written, keyed by the member's JVM name, in the order they are
     * written. A member named with `@JsonProperty` reports that name; every other member reports its name under the
     * store's [casing]. This is what a query against the stored JSON has to use.
     */
    fun jsonNames(type: Class<*>): Map<String, String> {
        val names = LinkedHashMap<String, String>()
        val description = mapper._serializationContext().introspectBeanDescription(mapper.constructType(type))
        for (property in description.findProperties()) {
            if (property.couldSerialize()) names[property.internalName] = property.name
        }
        return names
    }

    /**
     * What is stored for [value] as a member's value: its ordinal (an `Int`) or its name as declared (a `String`),
     * by [enumStorage]. An enum that declares its own form (`@JsonValue`, `@JsonProperty` on a constant)
     * reports that form.
     */
    fun storedEnumValue(value: Enum<*>): Any {
        val tree = mapper.valueToTree<tools.jackson.databind.JsonNode>(value)
        return if (tree.isIntegralNumber) tree.asInt() else tree.asString()
    }

    /** The modules in the store's mapper, by name and in order: Jackson's Kotlin module, the store's own, the application's. */
    internal val moduleNames: List<String> get() = mapper.registeredModules().map { it.moduleName }

    override fun toString(): String = "StoreSerializer(enumStorage=$enumStorage, casing=$casing)"
}

/** `serializer.fromJson<Order>(json)`, for Kotlin. Java uses [StoreSerializer.fromJson] with a `Class`. */
inline fun <reified T> StoreSerializer.fromJson(json: String): T {
    @Suppress("UNCHECKED_CAST")
    return fromJson(json, object : tools.jackson.core.type.TypeReference<T>() {}.type) as T
}
