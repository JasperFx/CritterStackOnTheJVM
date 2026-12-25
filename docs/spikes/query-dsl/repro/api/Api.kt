package q

import kotlin.reflect.KFunction1
import kotlin.reflect.KProperty1

/** A where clause over documents of T. */
class Filter<T>(private val text: String) {
    infix fun and(other: Filter<T>): Filter<T> = Filter("(${text} and ${other.text})")
    infix fun or(other: Filter<T>): Filter<T> = Filter("(${text} or ${other.text})")
    operator fun not(): Filter<T> = Filter("not ${text}")
    override fun toString(): String = text
}

/** A path of member names from a document of T to a value of V. Invariant in V on purpose. */
open class MemberPath<T, V>(val names: List<String>, val kind: String = "member") {
    val text: String get() = names.joinToString(".")
    infix fun eq(value: V): Filter<T> = Filter("$text = ${show(value)}")
    infix fun ne(value: V): Filter<T> = Filter("$text != ${show(value)}")
    fun isNull(): Filter<T> = Filter("$text is null")
    infix fun isOneOf(values: Collection<V>): Filter<T> = Filter("$text in $values")
    override fun toString(): String = "$kind($text)"
}

fun show(value: Any?): String = if (value == null) "null" else "${value}:${value.javaClass.simpleName}"

class ComparablePath<T, V : Comparable<V>>(names: List<String>) : MemberPath<T, V>(names, "comparable") {
    infix fun gt(value: V): Filter<T> = Filter("$text > ${show(value)}")
    infix fun lt(value: V): Filter<T> = Filter("$text < ${show(value)}")
    fun desc(): String = "$text desc"
}

class StringPath<T>(names: List<String>) : MemberPath<T, String>(names, "string") {
    infix fun startsWith(value: String): Filter<T> = Filter("$text like ${value}%")
    infix fun gt(value: String): Filter<T> = Filter("$text > ${show(value)}")
}

class CollectionPath<T, E>(names: List<String>) : MemberPath<T, Collection<E>>(names, "collection") {
    infix fun any(filter: Filter<E>): Filter<T> = Filter("any($text: $filter)")
    infix fun contains(value: E): Filter<T> = Filter("$text contains ${show(value)}")
    fun isEmpty(): Filter<T> = Filter("$text is empty")
}

// ---- Kotlin front door A: property references, no plugin, no kotlin-reflect --------------------------------------

fun nameOf(reference: kotlin.reflect.KCallable<*>): String = reference.name

infix fun <T, V> KProperty1<T, V>.eq(value: V): Filter<T> = MemberPath<T, V>(listOf(name)).eq(value)
infix fun <T, V> KProperty1<T, V>.ne(value: V): Filter<T> = MemberPath<T, V>(listOf(name)).ne(value)
fun <T, V> KProperty1<T, V>.isNull(): Filter<T> = MemberPath<T, V>(listOf(name)).isNull()
infix fun <T, V> KProperty1<T, V>.isOneOf(values: Collection<V>): Filter<T> = MemberPath<T, V>(listOf(name)).isOneOf(values)
infix fun <T, V : Comparable<V>> KProperty1<T, V?>.gt(value: V): Filter<T> = ComparablePath<T, V>(listOf(name)).gt(value)
infix fun <T, V : Comparable<V>> KProperty1<T, V?>.lt(value: V): Filter<T> = ComparablePath<T, V>(listOf(name)).lt(value)
infix fun <T> KProperty1<T, String?>.startsWith(value: String): Filter<T> = StringPath<T>(listOf(name)).startsWith(value)
infix fun <T, E> KProperty1<T, Iterable<E>?>.any(filter: Filter<E>): Filter<T> = CollectionPath<T, E>(listOf(name)).any(filter)
@JvmName("anyArray")
infix fun <T, E> KProperty1<T, Array<E>?>.any(filter: Filter<E>): Filter<T> = CollectionPath<T, E>(listOf(name)).any(filter)
fun <T, E> KProperty1<T, Iterable<E>?>.any(filter: () -> Filter<E>): Filter<T> = CollectionPath<T, E>(listOf(name)).any(filter())
infix fun <T, E> KProperty1<T, Iterable<E>?>.contains(value: E): Filter<T> = CollectionPath<T, E>(listOf(name)).contains(value)
fun <T, V : Comparable<V>> KProperty1<T, V?>.desc(): String = "$name desc"

// nested members: Target::inner / Inner::number. The result is a MemberPath, invariant in its value type.
operator fun <T, M, V> KProperty1<T, M?>.div(next: KProperty1<M, V>): MemberPath<T, V> = MemberPath(listOf(name, next.name))
operator fun <T, M, V> MemberPath<T, M?>.div(next: KProperty1<M, V>): MemberPath<T, V> = MemberPath(names + next.name)
@JvmName("divNotNull")
operator fun <T, M : Any, V> MemberPath<T, M>.div(next: KProperty1<M, V>): MemberPath<T, V> = MemberPath(names + next.name)

// comparisons on a composed path: extension functions bounded by the value type
infix fun <T, V : Comparable<V>> MemberPath<T, out V?>.gt(value: V): Filter<T> = ComparablePath<T, V>(names).gt(value)
infix fun <T> MemberPath<T, out String?>.startsWith(value: String): Filter<T> = StringPath<T>(names).startsWith(value)
infix fun <T, E> MemberPath<T, out Iterable<E>?>.any(filter: Filter<E>): Filter<T> = CollectionPath<T, E>(names).any(filter)

// Java getters seen from Kotlin are function references
infix fun <T, V : Comparable<V>> KFunction1<T, V?>.gt(value: V): Filter<T> = ComparablePath<T, V>(listOf("fn:" + name)).gt(value)
infix fun <T, V> KFunction1<T, V>.eq(value: V): Filter<T> = MemberPath<T, V>(listOf("fn:" + name)).eq(value)

// ---- the query ----------------------------------------------------------------------------------------------------

class Row2<A, B>(val first: A, val second: B)

class Query<T>(private val text: String = "query") {
    fun where(filter: Filter<in T>): Query<T> = Query("$text where $filter")
    fun <A, B> select(a: KProperty1<T, A>, b: KProperty1<T, B>): List<Row2<A, B>> = emptyList()
    fun <R : Any> selectInto(type: Class<R>, vararg members: Pair<KProperty1<R, *>, MemberPath<T, *>>): List<R> = emptyList()
    override fun toString(): String = text
}

infix fun <R, V, T> KProperty1<R, V>.from(source: KProperty1<T, V>): Pair<KProperty1<R, *>, MemberPath<T, *>> = this to MemberPath<T, V>(listOf(source.name))

// string paths: the escape hatch
fun <T, V> path(type: Class<T>, path: String, valueType: Class<V>): MemberPath<T, V> = MemberPath(path.split('.'), "string-path")
