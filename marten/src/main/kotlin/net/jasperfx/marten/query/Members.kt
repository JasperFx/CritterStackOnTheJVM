package net.jasperfx.marten.query

import java.io.ObjectOutputStream
import java.io.OutputStream
import java.io.Serializable
import java.lang.invoke.SerializedLambda

/** A method reference to a getter of [T] that answers a [V]: `Target::getInner`, a record's `Target::inner`. */
fun interface Getter<T, V> : Serializable {
    fun get(instance: T): V?
}

/** A method reference to a getter that answers a `String`. */
fun interface StringGetter<T> : Serializable {
    fun get(instance: T): String?
}

/** A method reference to a getter that answers a `boolean` or a `Boolean`. */
fun interface BooleanGetter<T> : Serializable {
    fun get(instance: T): Boolean?
}

/** A method reference to a getter that answers a number, a date, a time or a `UUID`. */
fun interface ComparableGetter<T, V : Comparable<V>> : Serializable {
    fun get(instance: T): V?
}

/** A method reference to a getter that answers a list or a set. */
/**
 * A getter of a `LocalDate`, which is comparable to a wider type than itself (`ChronoLocalDate`), so the
 * [ComparableGetter] overloads do not take it.
 */
fun interface LocalDateGetter<T> : Serializable {
    fun get(instance: T): java.time.LocalDate?
}

/** A getter of a `LocalDateTime`, for the same reason as [LocalDateGetter]. */
fun interface LocalDateTimeGetter<T> : Serializable {
    fun get(instance: T): java.time.LocalDateTime?
}

fun interface CollectionGetter<T, E> : Serializable {
    fun get(instance: T): Collection<E>?
}

/**
 * The Java front door: a path from a method reference. One name, overloaded by what the getter answers, so that
 * `member(Target::getName)` is a [StringPath] and `member(Target::getNumber)` a [ComparablePath], and the compiler
 * offers each only the operators its type has.
 *
 * ```java
 * member(Target::getInner).then(Inner::getNumber).gt(5)
 * member(Target::getChildren).any(member(Child::getNumber).gt(5))
 * ```
 *
 * Kotlin code uses the property-reference forms (`Target::number gt 5`): a Kotlin reference handed to these
 * functions names a method the compiler made, not the member, and is refused when the query is built.
 */
object Members {
    @JvmStatic
    fun <T> member(getter: StringGetter<T>): StringPath<T> = StringPath(listOf(MethodReferences.read(getter)))

    @JvmStatic
    fun <T> member(getter: BooleanGetter<T>): BooleanPath<T> = BooleanPath(listOf(MethodReferences.read(getter)))

    @JvmStatic
    fun <T, V : Comparable<V>> member(getter: ComparableGetter<T, V>): ComparablePath<T, V> = ComparablePath(listOf(MethodReferences.read(getter)))

    @JvmStatic
    fun <T> member(getter: LocalDateGetter<T>): ComparablePath<T, java.time.LocalDate> = ComparablePath(listOf(MethodReferences.read(getter)))

    @JvmStatic
    fun <T> member(getter: LocalDateTimeGetter<T>): ComparablePath<T, java.time.LocalDateTime> = ComparablePath(listOf(MethodReferences.read(getter)))

    @JvmStatic
    fun <T, E> member(getter: CollectionGetter<T, E>): CollectionPath<T, E> = CollectionPath(listOf(MethodReferences.read(getter)))

    @JvmStatic
    fun <T, V> member(getter: Getter<T, V>): ObjectPath<T, V> = ObjectPath(listOf(MethodReferences.read(getter)))

    /**
     * One member of a projection: the result's member [target] is filled from the document's member [source].
     * Java's form of Kotlin's `Summary::name from Target::name`.
     */
    @JvmStatic
    fun <R, T, V> bind(target: Getter<R, V>, source: MemberPath<T, V>): Binding<R, T> = Binding(MethodReferences.read(target), source.steps)

    // ---- the string forms: a path of the names the classes declare, as a mapping takes for an index ----

    /** In `any` and `all` over a collection of scalars, the element itself: `any(element(Integer.class).gt(3))`. */
    @ProposedQueryApi
    @JvmStatic
    fun <E : Comparable<E>> element(type: Class<E>): ComparablePath<E, E> = proposed("element(type)")

    /** [element] for a collection of strings. */
    @ProposedQueryApi
    @JvmStatic
    fun textElement(): StringPath<String> = proposed("textElement()")

    /** The member [path] names in a document of [type], as a string: `"inner.name"`. */
    @JvmStatic
    fun <T> string(type: Class<T>, path: String): StringPath<T> = StringPath(named(path))

    /** The member [path] names, as a `boolean`. */
    @JvmStatic
    fun <T> bool(type: Class<T>, path: String): BooleanPath<T> = BooleanPath(named(path))

    /** The member [path] names, as a value of [valueType] with an order: `"inner.number"`, `Integer.class`. */
    @JvmStatic
    fun <T, V : Comparable<V>> comparable(type: Class<T>, path: String, valueType: Class<V>): ComparablePath<T, V> = ComparablePath(named(path))

    /** The member [path] names, as a collection of [elementType]. */
    @JvmStatic
    fun <T, E> collection(type: Class<T>, path: String, elementType: Class<E>): CollectionPath<T, E> = CollectionPath(named(path))

    /** The member [path] names, whatever its type: for `eq`, `ne`, a null test, an ordering and a projection. */
    @JvmStatic
    fun <T, V> path(type: Class<T>, path: String, valueType: Class<V>): MemberPath<T, V> = MemberPath(named(path))

    private fun named(path: String): List<PathStep> {
        require(path.isNotBlank()) { "A member path cannot be empty" }
        return path.split('.').map { NamedStep(it) }
    }
}

/** Reads the method a Java method reference names. */
internal object MethodReferences {
    /**
     * The method [reference] names, read from its `SerializedLambda`. The lambda is written to an
     * `ObjectOutputStream` that keeps the `SerializedLambda` and writes nothing: calling the lambda's private
     * `writeReplace` by reflection fails when the application is a named module that does not open its package to
     * this library, and this does not (docs/spikes/query-dsl/FINDINGS.md).
     */
    fun read(reference: Serializable): PathStep {
        val lambda = try {
            Capture().also { it.writeObject(reference) }.found
        } catch (e: Exception) {
            return RefusedStep("A member is named by a method reference, such as Target::getNumber. What was handed over could not be read as one: $e")
        } ?: return RefusedStep(
            "A member is named by a method reference, such as Target::getNumber. What was handed over is a ${reference.javaClass.name}, which is none")
        val method = lambda.implMethodName
        // javac names a lambda's body lambda$<method>$<n>; Kotlin names the method it makes for a reference
        // <file>$lambda$<n> or <method>$<name>: none of them is a member of the document
        if (method.contains('$')) return RefusedStep(
            "A member is named by a method reference to its getter, such as Target::getNumber. What was handed over is a lambda with a body, " +
                "or a Kotlin reference (Kotlin code names a member by its property: Target::number gt 5), so it names the compiler's method " +
                "'$method' and no member")
        return MethodStep(lambda.implClass.replace('/', '.'), method)
    }

    private class Capture : ObjectOutputStream(OutputStream.nullOutputStream()) {
        var found: SerializedLambda? = null

        init {
            enableReplaceObject(true)
        }

        override fun replaceObject(obj: Any?): Any? {
            if (obj is SerializedLambda) {
                found = obj
                return null
            }
            return obj
        }
    }
}
