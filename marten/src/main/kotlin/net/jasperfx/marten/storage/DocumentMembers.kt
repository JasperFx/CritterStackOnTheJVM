package net.jasperfx.marten.storage

import net.jasperfx.marten.InvalidDocumentException
import java.lang.reflect.AccessibleObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * One member of a document type, as the store reads and writes it: the id, and a member a column is mapped onto
 * (the version, #37). Read with core reflection, resolved once per mapping.
 *
 * [write] is null for a read-only member: a Kotlin `val`, a record component, a getter with no setter, a final or
 * non-public field with no setter. The store never copies a document to change such a member.
 */
internal class DocumentMember(
    /** The member's name as the document declares it: a field, a record component, or a getter's property name. */
    val name: String,
    val type: Class<*>,
    val read: (Any) -> Any?,
    val write: ((Any, Any?) -> Unit)?,
) {
    val isSettable: Boolean get() = write != null
}

/**
 * Finds the members of a document type. A member is a record component, a public getter with no parameter
 * (`getId()`, or `id()`), or a field, declared on the type or inherited; looked for in that order.
 *
 * Kotlin mangles the accessors of a property whose type is a value class (`getId-<hash>`): what follows the `-` is
 * not part of the name. Nothing here is state.
 */
internal object DocumentMembers {
    /** The member called [name]: a record component, a getter (by its property name or its own), or a field. */
    fun named(type: Class<*>, name: String): DocumentMember? {
        components(type).firstOrNull { it.name == name }?.let { return ofMethod(name, it.accessor) }
        getters(type).firstOrNull { propertyName(it) == name || it.name == name }?.let { return ofMethod(name, it) }
        return instanceFields(type).firstOrNull { it.name == name }?.let(::ofField)
    }

    /** The first member annotated with [annotation], on its record component, its getter or its field. */
    fun annotated(type: Class<*>, annotation: Class<out Annotation>): DocumentMember? {
        components(type).firstOrNull { it.isAnnotationPresent(annotation) || it.accessor.isAnnotationPresent(annotation) }
            ?.let { return ofMethod(it.name, it.accessor) }
        val getters = getters(type)
        getters.firstOrNull { it.isAnnotationPresent(annotation) }?.let { return ofMethod(propertyName(it), it) }
        return instanceFields(type).firstOrNull { it.isAnnotationPresent(annotation) }?.let { preferGetter(it, getters) }
    }

    /**
     * Every member annotated with [annotation], by name, with its annotation: the record components in their order,
     * then the fields in theirs (the type's own before its superclasses'), then the getters by name. A member
     * annotated in two places is reported once, for the first.
     */
    fun <A : Annotation> allAnnotated(type: Class<*>, annotation: Class<A>): List<Pair<String, A>> {
        val found = LinkedHashMap<String, A>()
        for (component in components(type)) {
            (component.getAnnotation(annotation) ?: component.accessor.getAnnotation(annotation))?.let { found.putIfAbsent(component.name, it) }
        }
        // fields before getters here: a class's fields are in the order declared, its methods in no order at all
        for (field in instanceFields(type)) field.getAnnotation(annotation)?.let { found.putIfAbsent(field.name, it) }
        for (getter in getters(type).sortedBy { it.name }) getter.getAnnotation(annotation)?.let { found.putIfAbsent(propertyName(getter), it) }
        return found.map { it.key to it.value }
    }

    /** The member called [name] whatever its case: how the id is found when nothing names it. */
    fun called(type: Class<*>, name: String): DocumentMember? {
        components(type).firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return ofMethod(it.name, it.accessor) }
        getters(type).firstOrNull { propertyName(it).equals(name, ignoreCase = true) }?.let { return ofMethod(propertyName(it), it) }
        return instanceFields(type).firstOrNull { it.name.equals(name, ignoreCase = true) }?.let(::ofField)
    }

    /**
     * The member a snapshot's version is written to, when it maps no revision member of its own: the part of
     * JasperFx's `AggregateVersioning.VersionMemberFor` that goes by name. A settable `int` or `long` property
     * called `version`, in any case; else an `int` or `long` field called so, public or not, that is not final.
     * A member annotated [net.jasperfx.projections.Ignore] is not it, and neither is a `version` of another type.
     */
    fun aggregateVersion(type: Class<*>): DocumentMember? {
        val ignore = net.jasperfx.projections.Ignore::class.java
        for (getter in getters(type).sortedBy { it.name }) {
            val name = propertyName(getter)
            if (!name.equals("version", ignoreCase = true) || !isRevision(getter.returnType) || getter.isAnnotationPresent(ignore)) continue
            val member = ofMethod(name, getter)
            if (member.isSettable && instanceFields(type).none { it.name == name && it.isAnnotationPresent(ignore) }) return member
        }
        for (field in instanceFields(type)) {
            if (!field.name.equals("version", ignoreCase = true) || !isRevision(field.type) || field.isAnnotationPresent(ignore)) continue
            if (Modifier.isFinal(field.modifiers)) continue
            open(field, field.declaringClass)
            return DocumentMember(field.name, field.type, { target -> field.get(target) }, { target, value -> field.set(target, value) })
        }
        return null
    }

    private fun isRevision(type: Class<*>): Boolean = box(type) == Int::class.javaObjectType || box(type) == Long::class.javaObjectType

    /** Every instance field, the type's own first, then its superclasses'. */
    fun instanceFields(type: Class<*>): List<Field> {
        val out = ArrayList<Field>()
        var c: Class<*>? = type
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) if (!Modifier.isStatic(f.modifiers) && !f.isSynthetic) out.add(f)
            c = c.superclass
        }
        return out
    }

    fun open(member: AccessibleObject, owner: Class<*>) {
        if (!member.trySetAccessible()) throw InvalidDocumentException(
            "${owner.name} is not open to reflection, so the store cannot read its members: export or open its package to the store's module")
    }

    /** The wrapper type of a primitive `int` or `long`; any other type as it is. */
    fun box(type: Class<*>): Class<*> = when (type) {
        Int::class.javaPrimitiveType -> Int::class.javaObjectType
        Long::class.javaPrimitiveType -> Long::class.javaObjectType
        Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
        else -> type
    }

    private fun components(type: Class<*>) = if (type.isRecord) type.recordComponents.toList() else emptyList()

    private fun getters(type: Class<*>): List<Method> =
        type.methods.filter { it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && it.returnType != Void.TYPE && it.declaringClass != Any::class.java }

    /** A Kotlin property annotated on its field is read through its getter when it has a public one. */
    private fun preferGetter(field: Field, getters: List<Method>): DocumentMember =
        getters.firstOrNull { propertyName(it) == field.name && it.returnType == field.type }?.let { ofMethod(field.name, it) } ?: ofField(field)

    /** `getId` is the property `id`; any other method is named as it is (`id()`). */
    private fun propertyName(getter: Method): String {
        val name = getter.name.substringBefore('-')
        return if (name.length > 3 && name.startsWith("get") && name[3].isUpperCase()) name[3].lowercaseChar() + name.substring(4) else name
    }

    private fun ofMethod(name: String, method: Method): DocumentMember {
        open(method, method.declaringClass)
        return DocumentMember(name, method.returnType, { target -> method.invoke(target) }, setter(method.declaringClass, name, method.returnType))
    }

    private fun ofField(field: Field): DocumentMember {
        open(field, field.declaringClass)
        val write: ((Any, Any?) -> Unit)? = setter(field.declaringClass, field.name, field.type)
            ?: if (Modifier.isPublic(field.modifiers) && !Modifier.isFinal(field.modifiers)) { target, value -> field.set(target, value) } else null
        return DocumentMember(field.name, field.type, { target -> field.get(target) }, write)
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
}
