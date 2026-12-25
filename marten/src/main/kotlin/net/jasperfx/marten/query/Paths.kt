package net.jasperfx.marten.query

/**
 * One part of a member path, as the caller named it. A path is resolved against the document type, to the names the
 * store's serializer writes, when the query is built and not before: a path holds no store.
 */
internal sealed class PathStep

/** A member named as its class declares it: a Kotlin property reference, or a part of a string path. */
internal class NamedStep(val name: String) : PathStep() {
    override fun toString(): String = name
}

/**
 * A member named by a method: a Java method reference (`Target::getNumber`, a record's `Target::number`), or a Kotlin
 * reference to a Java getter. [owner] is the class the reference names, as the JVM writes it, when it is known.
 */
internal class MethodStep(val owner: String?, val method: String) : PathStep() {
    override fun toString(): String = "$method()"
}

/** Something that names no member: a lambda with a body, or a Kotlin reference handed to the Java factory. */
internal class RefusedStep(val reason: String) : PathStep() {
    override fun toString(): String = "?"
}

/**
 * A path from a document of [T] to a member of type [V]: what a filter, an ordering and a projection are written
 * over. Kotlin makes one from property references (`Target::inner / Inner::number`), Java from method references
 * (`member(Target::getInner).then(Inner::getNumber)`), and both from a string of declared names ([Members.path]).
 *
 * Invariant in [V] on purpose: a value of another type is refused by the compiler.
 */
open class MemberPath<T, V> internal constructor(internal val steps: List<PathStep>) {
    /** `member = value`; with a null, `member is null`, as Marten reads `x.Member == null`. */
    infix fun eq(value: V): Filter<T> = Filter(CompareNode(steps, "=", value))

    /** `member != value`; with a null, `member is not null`. */
    infix fun ne(value: V): Filter<T> = Filter(CompareNode(steps, "!=", value))

    fun isNull(): Filter<T> = Filter(CompareNode(steps, "=", null))

    fun isNotNull(): Filter<T> = Filter(CompareNode(steps, "!=", null))

    /** Marten's `IsOneOf`: `member = ANY(?)`. */
    infix fun isOneOf(values: Collection<V>): Filter<T> = Filter(OneOfNode(steps, ArrayList<Any?>(values)))

    /** This member, ascending, for [DocumentQuery.orderBy]. */
    fun asc(): Ordering<T> = Ordering(steps, false)

    /** This member, descending. */
    fun desc(): Ordering<T> = Ordering(steps, true)

    override fun toString(): String = steps.joinToString(".")
}

/**
 * A member whose values have an order: a number, a date, a time, a `UUID`. The class has no bound on [V]: the
 * factories that make one have it (`V : Comparable<V>`, and forms of their own for the dates that are comparable to
 * a wider type, as `LocalDate` is).
 */
class ComparablePath<T, V> internal constructor(steps: List<PathStep>) : MemberPath<T, V>(steps) {
    infix fun gt(value: V): Filter<T> = Filter(CompareNode(steps, ">", value))
    infix fun ge(value: V): Filter<T> = Filter(CompareNode(steps, ">=", value))
    infix fun lt(value: V): Filter<T> = Filter(CompareNode(steps, "<", value))
    infix fun le(value: V): Filter<T> = Filter(CompareNode(steps, "<=", value))
}

/** A `String` member. */
class StringPath<T> internal constructor(steps: List<PathStep>) : MemberPath<T, String>(steps) {
    infix fun gt(value: String): Filter<T> = Filter(CompareNode(steps, ">", value))
    infix fun ge(value: String): Filter<T> = Filter(CompareNode(steps, ">=", value))
    infix fun lt(value: String): Filter<T> = Filter(CompareNode(steps, "<", value))
    infix fun le(value: String): Filter<T> = Filter(CompareNode(steps, "<=", value))

    /** Marten's `StartsWith`: `member LIKE 'value%'`, the value escaped and bound. */
    infix fun startsWith(value: String): Filter<T> = Filter(LikeNode(steps, LikeShape.STARTS_WITH, value))

    /** Marten's `EndsWith`. */
    infix fun endsWith(value: String): Filter<T> = Filter(LikeNode(steps, LikeShape.ENDS_WITH, value))

    /** Marten's `Contains` on a string. */
    infix fun contains(value: String): Filter<T> = Filter(LikeNode(steps, LikeShape.CONTAINS, value))
}

/** A `boolean` member. */
class BooleanPath<T> internal constructor(steps: List<PathStep>) : MemberPath<T, Boolean>(steps) {
    /** Marten's `Where(x => x.Flag)`: the member is there and true. */
    fun isTrue(): Filter<T> = Filter(BooleanNode(steps, true))

    /** Marten's `Where(x => !x.Flag)`: the member is missing or false. */
    fun isFalse(): Filter<T> = Filter(BooleanNode(steps, false))
}

/** A list, a set or an array member, of elements of [E]. */
class CollectionPath<T, E> internal constructor(steps: List<PathStep>) : MemberPath<T, Collection<E>>(steps) {
    /** Marten's `Any(predicate)`: some element satisfies [filter], which is written over the element's own members. */
    infix fun any(filter: Filter<E>): Filter<T> = Filter(AnyNode(steps, filter.node))

    /** Marten's `Any()`: the collection has an element. */
    fun isNotEmpty(): Filter<T> = Filter(AnyNode(steps, null))

    /** Marten's `Contains(value)` on a collection of scalars. */
    infix fun contains(value: E): Filter<T> = Filter(ContainsNode(steps, value))
}

/** A member that is an object with members of its own: Java goes into it with [then]. Kotlin writes `/`. */
class ObjectPath<T, V> internal constructor(steps: List<PathStep>) : MemberPath<T, V>(steps) {
    fun then(next: StringGetter<V>): StringPath<T> = StringPath(steps + MethodReferences.read(next))
    fun then(next: BooleanGetter<V>): BooleanPath<T> = BooleanPath(steps + MethodReferences.read(next))
    fun <N : Comparable<N>> then(next: ComparableGetter<V, N>): ComparablePath<T, N> = ComparablePath(steps + MethodReferences.read(next))
    fun <E> then(next: CollectionGetter<V, E>): CollectionPath<T, E> = CollectionPath(steps + MethodReferences.read(next))
    fun <N> then(next: Getter<V, N>): ObjectPath<T, N> = ObjectPath(steps + MethodReferences.read(next))
}

/** One member a query is ordered by, with its direction. */
class Ordering<T> internal constructor(internal val steps: List<PathStep>, internal val descending: Boolean)

/** One member of a projection: the member of the result it fills, and the document's member it is read from. */
class Binding<R, T> internal constructor(internal val target: PathStep, internal val source: List<PathStep>)
