package net.jasperfx.marten.storage

import net.jasperfx.marten.DocumentIdRequiredException
import net.jasperfx.marten.DocumentIdTypeMismatchException
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.projections.Identity
import java.lang.reflect.AccessibleObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.time.LocalDate
import java.util.UUID

/**
 * The id column types: Marten's `uuid` and `varchar` ids, and the `date` of a day id (Marten's `DateOnly` id, #6341).
 * Numeric ids come with a later issue.
 */
internal enum class IdColumnType(val sqlType: String) {
    UUID("uuid"),
    STRING("varchar"),
    DATE("date"),
}

/**
 * The id member of a document type and how to read it: the JVM form of JasperFx's `DocumentIdentity.FindIdMember`
 * and of Marten's `ValueTypeIdGeneration` for a strong-typed id.
 *
 * The member is, in this order: the one named in the mapping; one annotated [Identity]; one called `id`, whatever
 * its case. A member is a record component, a public getter with no parameter (`getId()`, or `id()`), or a field,
 * declared on the type or inherited. Its type is `UUID`, `String`, `LocalDate`, or a type that wraps exactly one of
 * them (a record with one component, or a class with one instance field): the column then holds the wrapped value.
 *
 * **A Kotlin `@JvmInline value class`** is not such a wrapping type: the compiler erases it, so the member holds the
 * underlying `UUID`, `String` or `LocalDate` and its accessors carry a mangled name (`getId-<hash>`), which is read
 * here as the property it is. The mapping, the column and the identity map's key are the underlying type's. An id
 * handed to a session as the value class (boxed, because the parameter is `Any`) is unwrapped by [keyOf].
 *
 * **Assignment** (#36). The store gives a document an id only when both hold: the member is settable (a Kotlin `var`
 * or a Java setter, found as `set<Name>`; or a public field that is not final) and it holds the empty value (null, the
 * nil `UUID`, an empty `String`, the first day of year 1 that .NET's `default(DateOnly)` is, or a wrapping type holding
 * one of those). A read-only member (a `val`, a record component, a getter with
 * no setter) with an empty id fails the call that stores the document: the store never copies a document to give it
 * an id. Only a `UUID` is ever generated; a `String` or a day is the application's to set.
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
    /** True when the id is a type wrapping a `UUID`, a `String` or a `LocalDate`. */
    val isStrongTyped: Boolean get() = unwrap != null

    /** The document's id as its member holds it (a `UUID`, a `String` or the wrapping type): the identity map's key. */
    fun idOf(document: T): Any = read(document)
        ?: throw IllegalArgumentException("The id of a ${documentType.name} is null: its member '$memberName' must be set before the document is stored")

    /** True when the store can write the id member: see the class comment. */
    val isSettable: Boolean get() = write != null

    /** True for null, the nil `UUID`, an empty `String`, .NET's default day, and a wrapping type that holds one of them. */
    fun isEmpty(id: Any?): Boolean {
        if (id == null) return true
        val value = if (unwrap != null && declaredType.isInstance(id)) unwrap.invoke(id) ?: return true else id
        return when (value) {
            is UUID -> value.mostSignificantBits == 0L && value.leastSignificantBits == 0L
            is String -> value.isEmpty()
            is LocalDate -> value == DOTNET_DEFAULT_DAY
            else -> false
        }
    }

    /**
     * The document's id, given one first when it is empty and the store may assign it: Marten's `AssignIdentity`.
     * [newUuid] is the store's generator. An empty id the store cannot assign is refused, naming the ways out.
     */
    fun assignIfEmpty(document: T, newUuid: () -> UUID): Any {
        val current = read(document)
        if (current != null && !isEmpty(current)) return current
        val member = "${documentType.name}.$memberName"
        if (columnType != IdColumnType.UUID) throw DocumentIdRequiredException(
            "$member is ${if (current == null) "null" else "empty"}: only a UUID id is ever generated, so a ${declaredType.simpleName} id " +
                "must be set before the document is stored" + if (columnType == IdColumnType.DATE) " (0001-01-01, .NET's default day, counts as not set)" else "")
        val setter = write ?: throw DocumentIdRequiredException(
            "$member is ${if (current == null) "null" else "empty"} and cannot be assigned, because the member is read-only (a val, a record " +
                "component, or a getter with no setter). Either set the id before storing the document (UUID.randomUUID(), or " +
                "SequentialGuid.nextPostgresOrder() for ids that sort by creation time), or make the member settable (a Kotlin var, " +
                "a Java setter). The store never copies a document to give it an id.")
        val generated = newUuid()
        val id: Any = if (unwrap == null) generated else (wrap ?: throw DocumentIdRequiredException(
            "$member is empty and cannot be assigned: ${declaredType.name} has no constructor taking a UUID for the store to call. " +
                "Set the id before storing the document, or give the type such a constructor.")).invoke(generated)
        setter(document, id)
        return id
    }

    /** The document's id for an update: an empty one is refused, because an update never assigns. */
    fun required(document: T): Any {
        val current = read(document)
        if (current == null || isEmpty(current)) throw DocumentIdRequiredException(
            "${documentType.name}.$memberName is ${if (current == null) "null" else "empty"}: a document with no id is not stored, so it " +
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
        val inner = unboxed(id)
        if (inner != null && declaredType.isInstance(inner)) return inner
        throw DocumentIdTypeMismatchException(documentType, declaredType, id.javaClass)
    }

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

    /** The value the id column holds for [id]: a `UUID`, a `String` or a `LocalDate`. Refuses an id of another type. */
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
            val declared = box(member.type)
            val direct = columnTypeOf(declared)
            if (direct != null) return DocumentIdentity(type, member.name, declared, direct, member.read, member.write, null, null)

            if (declared == Int::class.javaObjectType || declared == Long::class.javaObjectType) throw InvalidDocumentException(
                "${type.name}.${member.name} is a ${member.type.simpleName}: numeric ids are not supported yet. Use a UUID, a String, a LocalDate, or a type wrapping one of them")
            val wrapped = wrappedValue(declared) ?: throw InvalidDocumentException(
                "${type.name}.${member.name} is a ${declared.name}, which cannot be an id: an id is a UUID, a String, a LocalDate, or a type wrapping " +
                    "exactly one of them (a record with one component, or a class with one field)")
            return DocumentIdentity(type, member.name, declared, wrapped.column, member.read, member.write, wrapped.unwrap, wrapped.wrap)
        }

        private class Member(val name: String, val type: Class<*>, val read: (Any) -> Any?, val write: ((Any, Any?) -> Unit)?)

        private class Wrapped(val column: IdColumnType, val unwrap: (Any) -> Any?, val wrap: ((Any) -> Any)?)

        private fun columnTypeOf(type: Class<*>): IdColumnType? = when (type) {
            UUID::class.java -> IdColumnType.UUID
            String::class.java -> IdColumnType.STRING
            LocalDate::class.java -> IdColumnType.DATE
            else -> null
        }

        private fun box(type: Class<*>): Class<*> = when (type) {
            Int::class.javaPrimitiveType -> Int::class.javaObjectType
            Long::class.javaPrimitiveType -> Long::class.javaObjectType
            else -> type
        }

        private fun findMember(type: Class<*>, named: String?): Member? {
            val fields = instanceFields(type)
            val getters = type.methods.filter { it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && it.returnType != Void.TYPE && it.declaringClass != Any::class.java }
            val components = if (type.isRecord) type.recordComponents.toList() else emptyList()

            if (named != null) {
                components.firstOrNull { it.name == named }?.let { return ofMethod(named, it.accessor) }
                getters.firstOrNull { propertyName(it) == named || it.name == named }?.let { return ofMethod(named, it) }
                return fields.firstOrNull { it.name == named }?.let(::ofField)
            }

            components.firstOrNull { it.isAnnotationPresent(Identity::class.java) || it.accessor.isAnnotationPresent(Identity::class.java) }
                ?.let { return ofMethod(it.name, it.accessor) }
            getters.firstOrNull { it.isAnnotationPresent(Identity::class.java) }?.let { return ofMethod(propertyName(it), it) }
            fields.firstOrNull { it.isAnnotationPresent(Identity::class.java) }?.let { return preferGetter(it, getters) }

            components.firstOrNull { it.name.equals("id", ignoreCase = true) }?.let { return ofMethod(it.name, it.accessor) }
            getters.firstOrNull { propertyName(it).equals("id", ignoreCase = true) }?.let { return ofMethod(propertyName(it), it) }
            return fields.firstOrNull { it.name.equals("id", ignoreCase = true) }?.let(::ofField)
        }

        /** A Kotlin property annotated on its field is read through its getter when it has a public one. */
        private fun preferGetter(field: Field, getters: List<Method>): Member =
            getters.firstOrNull { propertyName(it) == field.name && it.returnType == field.type }?.let { ofMethod(field.name, it) } ?: ofField(field)

        /**
         * `getId` is the property `id`; any other method is named as it is (`id()`). Kotlin mangles the accessors of a
         * property whose type is a value class (`getId-<hash>`): what follows the `-` is not part of the name.
         */
        private fun propertyName(getter: Method): String {
            val name = getter.name.substringBefore('-')
            return if (name.length > 3 && name.startsWith("get") && name[3].isUpperCase()) name[3].lowercaseChar() + name.substring(4) else name
        }

        /** Every instance field, the type's own first, then its superclasses'. */
        private fun instanceFields(type: Class<*>): List<Field> {
            val out = ArrayList<Field>()
            var c: Class<*>? = type
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) if (!Modifier.isStatic(f.modifiers) && !f.isSynthetic) out.add(f)
                c = c.superclass
            }
            return out
        }

        private fun ofMethod(name: String, method: Method): Member {
            open(method, method.declaringClass)
            return Member(name, method.returnType, { target -> method.invoke(target) }, setter(method.declaringClass, name, method.returnType))
        }

        private fun ofField(field: Field): Member {
            open(field, field.declaringClass)
            val write: ((Any, Any?) -> Unit)? = setter(field.declaringClass, field.name, field.type)
                ?: if (Modifier.isPublic(field.modifiers) && !Modifier.isFinal(field.modifiers)) { target, value -> field.set(target, value) } else null
            return Member(field.name, field.type, { target -> field.get(target) }, write)
        }

        /**
         * `set<Name>(type)` on [owner] or a superclass, whatever its visibility: a Kotlin `var`'s setter, or a Java one.
         * The setter of a value-class property is `set<Name>-<hash>`.
         */
        private fun setter(owner: Class<*>, property: String, type: Class<*>): ((Any, Any?) -> Unit)? {
            val name = "set" + property.replaceFirstChar { it.uppercaseChar() }
            var c: Class<*>? = owner
            while (c != null && c != Any::class.java) {
                for (m in c.declaredMethods) {
                    if ((m.name == name || m.name.startsWith("$name-")) && m.parameterCount == 1 && m.parameterTypes[0] == type && !Modifier.isStatic(m.modifiers)) {
                        if (!m.trySetAccessible()) return null
                        return { target, value -> m.invoke(target, value) }
                    }
                }
                c = c.superclass
            }
            return null
        }

        private fun open(member: AccessibleObject, owner: Class<*>) {
            if (!member.trySetAccessible()) throw InvalidDocumentException(
                "${owner.name} is not open to reflection, so its id cannot be read: export or open its package to the store's module")
        }

        /**
         * The column type of a type that wraps exactly one `UUID`, `String` or `LocalDate`, with the read that unwraps it and, where
         * the type has a constructor taking the wrapped value alone, the call that wraps one. Null for any other type.
         */
        private fun wrappedValue(type: Class<*>): Wrapped? {
            if (type.isRecord) {
                val component = type.recordComponents.singleOrNull() ?: return null
                val column = columnTypeOf(component.type) ?: return null
                val accessor = component.accessor
                open(accessor, type)
                return Wrapped(column, { id -> accessor.invoke(id) }, wrapper(type, component.type))
            }
            if (type.isPrimitive || type.isArray || type.isEnum || type.isInterface) return null
            val field = instanceFields(type).singleOrNull() ?: return null
            val column = columnTypeOf(field.type) ?: return null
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
