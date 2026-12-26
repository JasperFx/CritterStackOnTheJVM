package net.jasperfx.marten

import net.jasperfx.internal.ClassLookup
import net.jasperfx.internal.KeyLookup
import net.jasperfx.marten.json.StoreMapper
import tools.jackson.databind.JacksonModule
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember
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
class StoreSerializer internal constructor(private val options: SerializationOptions) {
    /** Marten's `ISerializer.EnumStorage`. */
    val enumStorage: EnumStorage = options.enumStorage

    /** Marten's `ISerializer.Casing`. */
    val casing: Casing = options.casing

    private val mapper: JsonMapper = StoreMapper.build(options)

    /**
     * A serializer with this one's settings and [modules] after its own, on a mapper of its own: for an integration
     * that writes JSON as the store does, beside the store (Spring Modulith's publications, #13). This one is not
     * changed, and is returned itself when there are no modules to add.
     */
    fun withModules(modules: Collection<JacksonModule>): StoreSerializer {
        if (modules.isEmpty()) return this
        val builder = options.toBuilder()
        modules.forEach { builder.addModule(it) }
        return StoreSerializer(builder.build())
    }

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
     * The members of each type a member path went through, by their JVM names: read on every patch action and
     * written once per type, so a [KeyLookup] (#27). Derived from the type and this serializer's settings alone.
     */
    private val membersByType = KeyLookup<JavaType, Map<String, PathMember>>()

    private class PathMember(val storedName: String, val type: JavaType, val accessor: AnnotatedMember?)

    private fun membersOf(type: JavaType): Map<String, PathMember> = membersByType.computeIfAbsent(type) {
        val members = HashMap<String, PathMember>()
        val description = mapper._serializationContext().introspectBeanDescription(type)
        for (property in description.findProperties()) {
            if (property.couldSerialize()) {
                val accessor = property.accessor
                // read by reflection for a duplicated field (#42), as the serializer itself reads it
                accessor?.fixAccess(true)
                members[property.internalName] = PathMember(property.name, property.primaryType, accessor)
            }
        }
        members
    }

    /**
     * [path] as it is stored for a document of [type] (#39): each part, separated by a `.`, is a member's name as
     * the class declares it and becomes the name [jsonNames] reports for it; after a member that is a map the next
     * part is a key, taken as it is written. What follows a member declared as `Object` (`Any`) is taken as written
     * too, since nothing says what it holds.
     *
     * Refused with an [IllegalArgumentException]: a part that names no member, a path that goes through a list
     * element, an empty part.
     */
    internal fun memberPath(type: Class<*>, path: String): MemberPath {
        if (path.isBlank()) throw IllegalArgumentException("A member path of ${type.name} is empty")
        val parts = path.split('.')
        val stored = StringBuilder(path.length + 8)
        var current: JavaType? = mapper.constructType(type)
        var afterKey = false
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isEmpty()) throw IllegalArgumentException("'$path' is not a member path of ${type.name}: it has an empty part")
            val at = current
            val name: String
            when {
                at == null -> name = part
                at.isMapLikeType -> {
                    name = part
                    current = known(at.contentType)
                    afterKey = true
                }
                at.isCollectionLikeType || at.isArrayType -> throw IllegalArgumentException(
                    "'$path' is not a member path of ${type.name}: '${parts[i - 1]}' is a list, and a path cannot go through a list element")
                else -> {
                    val member = membersOf(at)[part] ?: throw IllegalArgumentException(unknownMember(type, path, part, at, afterKey))
                    name = member.storedName
                    current = known(member.type)
                    afterKey = false
                }
            }
            if (i > 0) stored.append('.')
            stored.append(name)
        }
        return MemberPath(stored.toString(), kindOf(current), current?.rawClass?.simpleName ?: "Object")
    }

    /**
     * The members [path] names in a document of [type], one for each part (#42): where an index, a duplicated field
     * or a foreign key reads its value. Each part, separated by a `.`, is a member's name as the class declares it.
     * A member written as a scalar (a Kotlin value class, a type with `@JsonValue`, an `Optional`) is reported with
     * the type of what is written.
     *
     * Refused with an [IllegalArgumentException]: a part that names no member, a path that goes on through a list,
     * a map or a member that has no members of its own, an empty part.
     */
    internal fun memberSteps(type: Class<*>, path: String): List<MemberStep> {
        if (path.isBlank()) throw IllegalArgumentException("A member path of ${type.name} is empty")
        val parts = path.split('.')
        val steps = ArrayList<MemberStep>(parts.size)
        var at: JavaType = mapper.constructType(type)
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isEmpty()) throw IllegalArgumentException("'$path' is not a member path of ${type.name}: it has an empty part")
            if (i > 0) {
                val before = parts[i - 1]
                when {
                    at.isMapLikeType -> throw IllegalArgumentException(
                        "'$path' is not a member path of ${type.name}: '$before' is a map, and this path cannot go into a map")
                    at.isCollectionLikeType || at.isArrayType -> throw IllegalArgumentException(
                        "'$path' is not a member path of ${type.name}: '$before' is a list, and a path cannot go through a list element")
                }
            }
            val member = membersOf(at)[part] ?: throw IllegalArgumentException(unknownMember(type, path, part, at, false))
            val owner = at.rawClass
            at = written(member.type)
            steps.add(MemberStep(part, member.storedName, at, member.type, owner, member.accessor))
        }
        return steps
    }

    /** [type] as the serializer names it. */
    internal fun typeOf(type: Class<*>): JavaType = mapper.constructType(type)

    /**
     * The type of what is written for a member declared as [type]: [type] itself, or the value inside an `Optional`,
     * a Kotlin value class or a class that names its JSON form with `@JsonValue`.
     */
    internal fun written(type: JavaType): JavaType {
        var current = type
        // a wrapper of a wrapper is followed to its end; the bound stops a type that names itself
        for (depth in 0 until 8) {
            val next = when {
                current.isReferenceType -> current.referencedType
                current.isEnumType || current.isPrimitive || current.isContainerType -> null
                // the JDK's and Kotlin's own types are written as what they are
                current.rawClass.name.startsWith("java.") || current.rawClass.name.startsWith("kotlin.") -> null
                current.rawClass.isAnnotationPresent(JvmInline::class.java) ->
                    current.rawClass.declaredFields.firstOrNull { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
                        ?.let { mapper.typeFactory.constructType(it.genericType) }
                else -> mapper._serializationContext().introspectBeanDescription(current).findJsonValueAccessor()?.type
            } ?: return current
            current = next
        }
        return current
    }

    /** How a value of a class is turned into what is written for it, by class: null-object [NOT_WRAPPED] for a class written as itself. */
    private val unwrappers = ClassLookup<java.util.function.Function<Any, Any?>>()

    /**
     * What is written for [value], as a value: [value] itself, or what is inside an `Optional`, a Kotlin value class
     * or a class that names its JSON form with `@JsonValue`. The twin of [written], which says the same of a type.
     * A duplicated field binds it into its column (#42).
     */
    internal fun unwrapped(value: Any?): Any? {
        var current = value
        // a wrapper of a wrapper is followed to its end; the bound stops a value that holds itself
        for (depth in 0 until 8) {
            val at = current ?: return null
            if (at is java.util.Optional<*>) { current = at.orElse(null); continue }
            val unwrap = unwrappers.computeIfAbsent(at.javaClass) { unwrapperOf(it) }
            if (unwrap === NOT_WRAPPED) return at
            current = unwrap.apply(at)
        }
        return current
    }

    private fun unwrapperOf(type: Class<*>): java.util.function.Function<Any, Any?> {
        if (type.isEnum || type.isArray || type.isPrimitive || type.name.startsWith("java.") || type.name.startsWith("kotlin.") ||
            Collection::class.java.isAssignableFrom(type) || Map::class.java.isAssignableFrom(type) || Enum::class.java.isAssignableFrom(type)) return NOT_WRAPPED
        if (type.isAnnotationPresent(JvmInline::class.java)) {
            val field = type.declaredFields.firstOrNull { !java.lang.reflect.Modifier.isStatic(it.modifiers) } ?: return NOT_WRAPPED
            field.isAccessible = true
            return java.util.function.Function { field.get(it) }
        }
        val accessor = mapper._serializationContext().introspectBeanDescription(mapper.constructType(type)).findJsonValueAccessor() ?: return NOT_WRAPPED
        accessor.fixAccess(true)
        return java.util.function.Function { accessor.getValue(it) }
    }

    private fun unknownMember(type: Class<*>, path: String, part: String, at: JavaType, afterKey: Boolean): String {
        val members = membersOf(at).keys.sorted()
        val owner = at.rawClass.name
        val why = if (members.isEmpty()) "$owner has no members" else "$owner has no member '$part' (it has ${members.joinToString(", ")})"
        val key = if (afterKey) ". If '$part' was meant as part of a map key: a key that holds a '.' cannot be named in a path" else ""
        return "'$path' is not a member path of ${type.name}: $why$key"
    }

    /** [type] when it says what it holds; null for `Object` and a JSON tree. A reference (`Optional<T>`) is what it refers to. */
    private fun known(type: JavaType?): JavaType? = when {
        type == null || type.isJavaLangObject -> null
        tools.jackson.databind.JsonNode::class.java.isAssignableFrom(type.rawClass) -> null
        type.isReferenceType -> known(type.referencedType)
        else -> type
    }

    private fun kindOf(type: JavaType?): MemberKind {
        if (type == null) return MemberKind.UNKNOWN
        if (type.isMapLikeType) return MemberKind.MAP
        if (type.isCollectionLikeType || type.isArrayType) return MemberKind.COLLECTION
        val raw = type.rawClass
        return when {
            raw == Int::class.javaPrimitiveType || raw == Long::class.javaPrimitiveType || raw == Short::class.javaPrimitiveType ||
                raw == Byte::class.javaPrimitiveType || raw == Int::class.javaObjectType || raw == Long::class.javaObjectType ||
                raw == Short::class.javaObjectType || raw == Byte::class.javaObjectType || raw == java.math.BigInteger::class.java ->
                MemberKind.WHOLE_NUMBER
            raw == Double::class.javaPrimitiveType || raw == Float::class.javaPrimitiveType || Number::class.java.isAssignableFrom(raw) ->
                MemberKind.NUMBER
            else -> MemberKind.OTHER
        }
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

/** What a member path of a patch ends at, as far as the document type says (#39). */
internal enum class MemberKind {
    /** A `byte`, `short`, `int`, `long` or `BigInteger`. */
    WHOLE_NUMBER,

    /** Any other number. */
    NUMBER,

    /** A collection or an array. */
    COLLECTION,

    MAP,

    /** Declared as `Object`: it may hold anything, so nothing is checked. */
    UNKNOWN,

    OTHER,
}

/**
 * One part of a member path resolved by [StoreSerializer.memberSteps]: a member, the name it is stored under, the
 * type of what is written for it ([type]), the type the class declares it with ([declared]) and how it is read.
 */
internal class MemberStep(
    val name: String,
    val storedName: String,
    val type: JavaType,
    val declared: JavaType,
    /** The class the member was found on. */
    val owner: Class<*>,
    private val accessor: AnnotatedMember?,
) {
    /**
     * The member's value in [instance], as the serializer reads it. Null when [instance] is not of the class that
     * has the member (a row of a hierarchy's other class), as Marten's duplicated-field binder answers.
     */
    fun read(instance: Any): Any? {
        if (!owner.isInstance(instance)) return null
        return accessor?.getValue(instance)
    }
}

/** What [StoreSerializer.unwrapped] holds for a class that is written as itself. */
private val NOT_WRAPPED: java.util.function.Function<Any, Any?> = java.util.function.Function { it }

/** A member path resolved against a document type by [StoreSerializer.memberPath]. */
internal class MemberPath(
    /** The path as the stored JSON has it, `.` between its parts: what `mt_jsonb_patch` takes. */
    val stored: String,
    val kind: MemberKind,
    /** The simple name of the type the path ends at, for a message. */
    val typeName: String,
)
