package net.jasperfx.marten.storage

import net.jasperfx.marten.DocumentIdRequiredException
import net.jasperfx.marten.DocumentIdTypeMismatchException
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.projections.Identity
import java.lang.reflect.AccessibleObject
import java.lang.reflect.Field
import java.time.LocalDate
import java.util.UUID

/**
 * The id column types: Marten's `uuid` and `varchar` ids, the `date` of a day id (Marten's `DateOnly` id, #6341), and
 * the `integer` and `bigint` of an `int` and a `long` id, which are drawn from a HiLo sequence (#38).
 */
internal enum class IdColumnType(val sqlType: String) {
    UUID("uuid"),
    STRING("varchar"),
    DATE("date"),
    INT("integer"),
    LONG("bigint");

    /** True for an id drawn from a HiLo sequence: Marten's `IIdGeneration.IsNumeric`. */
    val isNumeric: Boolean get() = this == INT || this == LONG
}

/**
 * The id member of a document type and how to read it: the JVM form of JasperFx's `DocumentIdentity.FindIdMember`
 * and of Marten's `ValueTypeIdGeneration` for a strong-typed id.
 *
 * The member is, in this order: the one named in the mapping; one annotated [Identity]; one called `id`, whatever
 * its case. A member is a record component, a public getter with no parameter (`getId()`, or `id()`), or a field,
 * declared on the type or inherited. Its type is `UUID`, `String`, `LocalDate`, `int`, `long`, or a type that wraps
 * exactly one of them (a record with one component, or a class with one instance field): the column then holds the
 * wrapped value.
 *
 * **A Kotlin `@JvmInline value class`** is not such a wrapping type: the compiler erases it, so the member holds the
 * underlying `UUID`, `String`, `LocalDate`, `int` or `long` and its accessors carry a mangled name (`getId-<hash>`), which is read
 * here as the property it is. The mapping, the column and the identity map's key are the underlying type's. An id
 * handed to a session as the value class (boxed, because the parameter is `Any`) is unwrapped by [keyOf].
 *
 * **Assignment** (#36). The store gives a document an id only when both hold: the member is settable (a Kotlin `var`
 * or a Java setter, found as `set<Name>`; or a public field that is not final) and it holds the empty value (null, the
 * nil `UUID`, an empty `String`, the first day of year 1 that .NET's `default(DateOnly)` is, or a wrapping type holding
 * one of those). A read-only member (a `val`, a record component, a getter with
 * no setter) with an empty id fails the call that stores the document: the store never copies a document to give it
 * an id. A `UUID` is generated and an `int` or a `long` drawn from the type's HiLo sequence; a `String` or a day is
 * the application's to set.
 *
 * **Numeric ids** (#38). A plain `int` or `long` id is not set when it is zero or below, which is Marten's rule
 * (`HiloIntIdentification` keeps an id only when it is above zero); a wrapped one is not set only when it wraps zero
 * (`ValueTypeIdentification` compares with the default). An `int` given for a `long` id is taken as that `long`, as
 * Marten's `Load` widens it; nothing is narrowed.
 *
 * Read with core reflection, resolved once per mapping. Nothing here is static state.
 */
internal class DocumentIdentity<T : Any> private constructor(
    private val documentType: Class<T>,
    val memberName: String,
    val declaredType: Class<*>,
    val columnType: IdColumnType,
    private val read: (Any) -> Any?,
    private val write: ((Any, Any?) -> Unit)?,
    private val unwrap: ((Any) -> Any?)?,
    private val wrap: ((Any) -> Any)?,
) {
    /** True when the id is a type wrapping a `UUID`, a `String`, a `LocalDate`, an `int` or a `long`. */
    val isStrongTyped: Boolean get() = unwrap != null

    /** The document's id as its member holds it (a `UUID`, a `String` or the wrapping type): the identity map's key. */
    fun idOf(document: T): Any = read(document)
        ?: throw IllegalArgumentException("The id of a ${documentType.name} is null: its member '$memberName' must be set before the document is stored")

    /** True when the store can write the id member: see the class comment. */
    val isSettable: Boolean get() = write != null

    /**
     * Give [document] the [id] of its stream: Marten's `SetIdentity`, for the snapshot of a projection. A member
     * the store cannot write must hold the id already: the projection built the snapshot with it.
     */
    fun assign(document: T, id: Any) {
        val setter = write
        if (setter != null) {
            setter(document, keyOf(id))
        } else if (read(document) != keyOf(id)) {
            throw InvalidDocumentException(
                "${documentType.name}.$memberName is read-only and does not hold the id of the stream this snapshot was built from. " +
                    "Make the id settable, or build the snapshot with the id its evolve is given")
        }
    }

    /**
     * [streamId], a stream's `UUID` or `String` key, as this identity's member holds it: the value itself, or the
     * wrapping type around it (Marten's `SetIdentityFromGuid` / `SetIdentityFromString` on a value-type identified
     * storage). Null when the member can hold no id of that kind: another id type, or a wrapping type with no
     * constructor taking the value.
     */
    fun ofStream(streamId: Any): Any? {
        if (declaredType.isInstance(streamId)) return streamId
        if (unwrap == null || wrap == null) return null
        val fits = when (columnType) {
            IdColumnType.UUID -> streamId is UUID
            IdColumnType.STRING -> streamId is String
            else -> false
        }
        return if (fits) wrap.invoke(streamId) else null
    }

    /**
     * The reverse of [ofStream]: the `UUID` or the `String` that names the stream of an aggregate with the id [id],
     * when [id] is of this member's type (or the Kotlin value class around it). Null for any other value.
     */
    fun toStream(id: Any): Any? {
        val held = if (declaredType.isInstance(id)) id else unboxed(id)?.takeIf(declaredType::isInstance) ?: return null
        val value = if (unwrap == null) held else unwrap.invoke(held)
        return value.takeIf { it is UUID || it is String }
    }

    /**
     * True for null, the nil `UUID`, an empty `String`, .NET's default day, a number at zero or below, and a wrapping
     * type that holds one of them (a wrapped number only at zero).
     */
    fun isEmpty(id: Any?): Boolean {
        if (id == null) return true
        val wrapped = unwrap != null && declaredType.isInstance(id)
        val value = if (wrapped) unwrap!!.invoke(id) ?: return true else id
        return when (value) {
            is UUID -> value.mostSignificantBits == 0L && value.leastSignificantBits == 0L
            is String -> value.isEmpty()
            is LocalDate -> value == DOTNET_DEFAULT_DAY
            is Int -> if (wrapped) value == 0 else value <= 0
            is Long -> if (wrapped) value == 0L else value <= 0L
            else -> false
        }
    }

    /**
     * The document's id, given one first when it is empty and the store may assign it: Marten's `AssignIdentity`.
     * [newUuid] is the store's generator and [nextNumber] the type's HiLo sequence. An empty id the store cannot
     * assign is refused, naming the ways out.
     */
    fun assignIfEmpty(document: T, newUuid: () -> UUID, nextNumber: () -> Long): Any {
        val current = read(document)
        if (current != null && !isEmpty(current)) return current
        val member = "${documentType.name}.$memberName"
        val numeric = columnType.isNumeric
        val state = if (current == null) "null" else if (numeric) "not set" else "empty"
        if (columnType == IdColumnType.STRING || columnType == IdColumnType.DATE) throw DocumentIdRequiredException(
            "$member is $state: only a UUID id is ever generated and only an int or a long id drawn from a sequence, so a " +
                "${declaredType.simpleName} id must be set before the document is stored" +
                if (columnType == IdColumnType.DATE) " (0001-01-01, .NET's default day, counts as not set)" else "")
        val setter = write ?: throw DocumentIdRequiredException(
            if (numeric) "$member is $state and cannot be assigned, because the member is read-only (a val, a record component, or a " +
                "getter with no setter). Draw the id before the document is constructed, from the same HiLo sequence: " +
                "session.${if (columnType == IdColumnType.INT) "nextIntId" else "nextId"}(${documentType.simpleName}.class), or " +
                "session.${if (columnType == IdColumnType.INT) "nextIntId" else "nextId"}<${documentType.simpleName}>() in Kotlin. Or make " +
                "the member settable (a Kotlin var, a Java setter). The store never copies a document to give it an id."
            else "$member is $state and cannot be assigned, because the member is read-only (a val, a record " +
                "component, or a getter with no setter). Either set the id before storing the document (UUID.randomUUID(), or " +
                "SequentialGuid.nextPostgresOrder() for ids that sort by creation time), or make the member settable (a Kotlin var, " +
                "a Java setter). The store never copies a document to give it an id.")
        // the wrapping type is looked at before anything is drawn, so a type the store cannot build costs no id
        val wrapper = if (unwrap == null) null else wrap ?: throw DocumentIdRequiredException(
            "$member is $state and cannot be assigned: ${declaredType.name} has no constructor taking " +
                when (columnType) { IdColumnType.INT -> "an int"; IdColumnType.LONG -> "a long"; else -> "a UUID" } +
                " for the store to call. Set the id before storing the document, or give the type such a constructor.")
        val generated: Any = when (columnType) {
            IdColumnType.INT -> intId(nextNumber())
            IdColumnType.LONG -> nextNumber()
            else -> newUuid()
        }
        val id: Any = wrapper?.invoke(generated) ?: generated
        setter(document, id)
        return id
    }

    /** [next] as an `int` id. Marten casts and wraps round; here a sequence that has outgrown the member is refused. */
    fun intId(next: Long): Int {
        if (next > Int.MAX_VALUE) throw IllegalStateException(
            "The HiLo sequence of ${documentType.name} has passed the largest int: its id member '$memberName' must be a long to go on")
        return next.toInt()
    }

    /** The document's id for an update: an empty one is refused, because an update never assigns. */
    fun required(document: T): Any {
        val current = read(document)
        if (current == null || isEmpty(current)) throw DocumentIdRequiredException(
            "${documentType.name}.$memberName is ${if (current == null) "null" else if (columnType.isNumeric) "not set" else "empty"}: a document with no id is not stored, so it " +
                "cannot be updated. Use store or insert, which assign an id where they can")
        return current
    }

    /**
     * [id] as this identity takes one: an instance of the member's type, which is also the identity map's key. A
     * boxed Kotlin value class around that type is unwrapped, because the member itself holds the underlying value.
     * Anything else is refused: Marten's `DocumentIdTypeMismatchException`.
     */
    fun keyOf(id: Any): Any {
        if (declaredType.isInstance(id)) return id
        if (widens && id is Int) return id.toLong()
        val inner = unboxed(id)
        if (inner != null) {
            if (declaredType.isInstance(inner)) return inner
            if (widens && inner is Int) return inner.toLong()
        }
        throw DocumentIdTypeMismatchException(documentType, declaredType, id.javaClass)
    }

    // Marten's Load takes an int for a long id (QuerySession.Load); a wrapped long id is given as its own type only
    private val widens: Boolean = columnType == IdColumnType.LONG && unwrap == null

    // The value class last seen and its one field: a mapping meets one such type, if any. Per identity, so per store.
    @Volatile private var unboxer: Field? = null

    private fun unboxed(id: Any): Any? {
        val type = id.javaClass
        if (!type.isAnnotationPresent(JvmInline::class.java)) return null
        var field = unboxer
        if (field == null || field.declaringClass != type) {
            field = instanceFields(type).singleOrNull() ?: return null
            if (!field.trySetAccessible()) return null
            unboxer = field
        }
        return field.get(id)
    }

    /** The value the id column holds for [id]: a `UUID`, a `String`, a `LocalDate`, an `Int` or a `Long`. Refuses an id of another type. */
    fun columnValue(id: Any): Any {
        val key = keyOf(id)
        val value = if (unwrap == null) key else unwrap.invoke(key)
            ?: throw IllegalArgumentException("The ${declaredType.name} given as the id of a ${documentType.name} wraps null")
        if (value is LocalDate && value.year !in 1..9999) throw IllegalArgumentException(
            "$value cannot be the id of a ${documentType.name}: a day id is within the years 1 to 9999, the range of .NET's DateOnly")
        return value
    }

    companion object {
        /** `default(DateOnly)` in .NET, which Marten refuses as a day id: the JVM's empty value for a day. */
        private val DOTNET_DEFAULT_DAY: LocalDate = LocalDate.of(1, 1, 1)

        fun <T : Any> resolve(type: Class<T>, named: String?): DocumentIdentity<T> {
            val member = findMember(type, named) ?: throw InvalidDocumentException(
                if (named != null) "${type.name} has no member '$named' to use as its id"
                else "${type.name} has no id member: name a field, record component or getter 'id', annotate one with @Identity, " +
                    "or name it in the mapping")
            val declared = DocumentMembers.box(member.type)
            val direct = columnTypeOf(declared)
            if (direct != null) return DocumentIdentity(type, member.name, declared, direct, member.read, member.write, null, null)

            val wrapped = wrappedValue(declared) ?: throw InvalidDocumentException(
                "${type.name}.${member.name} is a ${declared.name}, which cannot be an id: an id is a UUID, a String, a LocalDate, an int, a long, " +
                    "or a type wrapping exactly one of them (a record with one component, or a class with one field)")
            return DocumentIdentity(type, member.name, declared, wrapped.column, member.read, member.write, wrapped.unwrap, wrapped.wrap)
        }

        private class Wrapped(val column: IdColumnType, val unwrap: (Any) -> Any?, val wrap: ((Any) -> Any)?)

        private fun columnTypeOf(type: Class<*>): IdColumnType? = when (type) {
            UUID::class.java -> IdColumnType.UUID
            String::class.java -> IdColumnType.STRING
            LocalDate::class.java -> IdColumnType.DATE
            Int::class.javaObjectType -> IdColumnType.INT
            Long::class.javaObjectType -> IdColumnType.LONG
            else -> null
        }

        /**
         * The document id rule for a type that wraps one value, for a caller outside document mapping (the event
         * store's declared stream id types): the kind of value [type] wraps and the read that unwraps it, or null
         * when it is no such wrapper.
         */
        fun wrapperOf(type: Class<*>): Pair<IdColumnType, (Any) -> Any?>? = wrappedValue(type)?.let { it.column to it.unwrap }

        /** True when [type] has a member the default mapping would take as its id. */
        fun hasIdMember(type: Class<*>): Boolean = findMember(type, null) != null

        /** The member named in the mapping; else one annotated [Identity]; else one called `id`, whatever its case. */
        private fun findMember(type: Class<*>, named: String?): DocumentMember? =
            if (named != null) DocumentMembers.named(type, named)
            else DocumentMembers.annotated(type, Identity::class.java) ?: DocumentMembers.called(type, "id")

        private fun instanceFields(type: Class<*>): List<Field> = DocumentMembers.instanceFields(type)

        private fun open(member: AccessibleObject, owner: Class<*>) = DocumentMembers.open(member, owner)

        /**
         * The column type of a type that wraps exactly one `UUID`, `String`, `LocalDate`, `int` or `long`, with the read that unwraps it and, where
         * the type has a constructor taking the wrapped value alone, the call that wraps one. Null for any other type.
         */
        private fun wrappedValue(type: Class<*>): Wrapped? {
            if (type.isRecord) {
                val component = type.recordComponents.singleOrNull() ?: return null
                val column = columnTypeOf(DocumentMembers.box(component.type)) ?: return null
                val accessor = component.accessor
                open(accessor, type)
                return Wrapped(column, { id -> accessor.invoke(id) }, wrapper(type, component.type))
            }
            if (type.isPrimitive || type.isArray || type.isEnum || type.isInterface) return null
            val field = instanceFields(type).singleOrNull() ?: return null
            val column = columnTypeOf(DocumentMembers.box(field.type)) ?: return null
            open(field, type)
            return Wrapped(column, { id -> field.get(id) }, wrapper(type, field.type))
        }

        private fun wrapper(type: Class<*>, wrapped: Class<*>): ((Any) -> Any)? {
            val constructor = try { type.getDeclaredConstructor(wrapped) } catch (_: NoSuchMethodException) { return null }
            if (!constructor.trySetAccessible()) return null
            return { value -> constructor.newInstance(value) }
        }
    }
}
