package net.jasperfx.marten.storage

import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.projections.Identity
import java.lang.reflect.AccessibleObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.UUID

/** The two id column types of this step: Marten's `uuid` and `varchar` ids. Numeric ids come with a later issue. */
internal enum class IdColumnType(val sqlType: String) {
    UUID("uuid"),
    STRING("varchar"),
}

/**
 * The id member of a document type and how to read it: the JVM form of JasperFx's `DocumentIdentity.FindIdMember`
 * and of Marten's `ValueTypeIdGeneration` for a strong-typed id.
 *
 * The member is, in this order: the one named in the mapping; one annotated [Identity]; one called `id`, whatever
 * its case. A member is a record component, a public getter with no parameter (`getId()`, or `id()`), or a field,
 * declared on the type or inherited. Its type is `UUID`, `String`, or a type that wraps exactly one of them (a record
 * with one component, or a class with one instance field): the column then holds the wrapped value.
 *
 * Read with core reflection, resolved once per mapping. Nothing here is static state.
 */
internal class DocumentIdentity<T : Any> private constructor(
    private val documentType: Class<T>,
    val memberName: String,
    val declaredType: Class<*>,
    val columnType: IdColumnType,
    private val read: (Any) -> Any?,
    private val unwrap: ((Any) -> Any?)?,
) {
    /** True when the id is a type wrapping a `UUID` or a `String`. */
    val isStrongTyped: Boolean get() = unwrap != null

    /** The document's id as its member holds it (a `UUID`, a `String` or the wrapping type): the identity map's key. */
    fun idOf(document: T): Any = read(document)
        ?: throw IllegalArgumentException("The id of a ${documentType.name} is null: its member '$memberName' must be set before the document is stored")

    /** The value the id column holds for [id]: a `UUID` or a `String`. Refuses an id of another type. */
    fun columnValue(id: Any): Any {
        if (!declaredType.isInstance(id)) throw IllegalArgumentException(
            "The id of a ${documentType.name} is a ${declaredType.name}, not a ${id.javaClass.name}")
        val unwrapper = unwrap ?: return id
        return unwrapper(id) ?: throw IllegalArgumentException("The ${declaredType.name} given as the id of a ${documentType.name} wraps null")
    }

    companion object {
        fun <T : Any> resolve(type: Class<T>, named: String?): DocumentIdentity<T> {
            val member = findMember(type, named) ?: throw InvalidDocumentException(
                if (named != null) "${type.name} has no member '$named' to use as its id"
                else "${type.name} has no id member: name a field, record component or getter 'id', annotate one with @Identity, " +
                    "or name it in the mapping")
            val declared = box(member.type)
            val direct = columnTypeOf(declared)
            if (direct != null) return DocumentIdentity(type, member.name, declared, direct, member.read, null)

            if (declared == Int::class.javaObjectType || declared == Long::class.javaObjectType) throw InvalidDocumentException(
                "${type.name}.${member.name} is a ${member.type.simpleName}: numeric ids are not supported yet. Use a UUID, a String, or a type wrapping one of them")
            val wrapped = wrappedValue(declared) ?: throw InvalidDocumentException(
                "${type.name}.${member.name} is a ${declared.name}, which cannot be an id: an id is a UUID, a String, or a type wrapping " +
                    "exactly one of them (a record with one component, or a class with one field)")
            return DocumentIdentity(type, member.name, declared, wrapped.first, member.read, wrapped.second)
        }

        private class Member(val name: String, val type: Class<*>, val read: (Any) -> Any?)

        private fun columnTypeOf(type: Class<*>): IdColumnType? = when (type) {
            UUID::class.java -> IdColumnType.UUID
            String::class.java -> IdColumnType.STRING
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

        /** `getId` is the property `id`; any other method is named as it is (`id()`). */
        private fun propertyName(getter: Method): String {
            val name = getter.name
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
            return Member(name, method.returnType) { target -> method.invoke(target) }
        }

        private fun ofField(field: Field): Member {
            open(field, field.declaringClass)
            return Member(field.name, field.type) { target -> field.get(target) }
        }

        private fun open(member: AccessibleObject, owner: Class<*>) {
            if (!member.trySetAccessible()) throw InvalidDocumentException(
                "${owner.name} is not open to reflection, so its id cannot be read: export or open its package to the store's module")
        }

        /** The column type and the unwrapping read of a type that wraps exactly one `UUID` or `String`, or null. */
        private fun wrappedValue(type: Class<*>): Pair<IdColumnType, (Any) -> Any?>? {
            if (type.isRecord) {
                val component = type.recordComponents.singleOrNull() ?: return null
                val column = columnTypeOf(component.type) ?: return null
                val accessor = component.accessor
                open(accessor, type)
                return column to { id -> accessor.invoke(id) }
            }
            if (type.isPrimitive || type.isArray || type.isEnum || type.isInterface) return null
            val field = instanceFields(type).singleOrNull() ?: return null
            val column = columnTypeOf(field.type) ?: return null
            open(field, type)
            return column to { id -> field.get(id) }
        }
    }
}
