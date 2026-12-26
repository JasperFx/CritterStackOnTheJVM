@file:JvmName("KotlinPaths")

package net.jasperfx.marten.query

import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.reflect.KFunction1
import kotlin.reflect.KProperty1

/*
 * The Kotlin front door: a member is named by its property reference, with no compiler plugin, no KSP and no
 * kotlin-reflect. All that is read of a reference is its name, which is the name the class declares.
 *
 *     Target::number gt 5
 *     Target::inner / Inner::number gt 5
 *     Target::children any (Child::number gt 5)
 *     (Target::name eq "a") and !(Target::flag.isTrue())
 *
 * What the compiler checks and what it does not is in docs/spikes/query-dsl/FINDINGS.md: a comparison, a string
 * operator, `any` and a nested path are checked; `eq`, `ne`, `isOneOf` and `contains` on a bare reference are not
 * (a property reference is covariant in its value), so those values are checked when the query is built.
 */

private fun step(property: KProperty1<*, *>): List<PathStep> = listOf(NamedStep(property.name))

// ---- a bare reference as a path ----

/** This property as a path, for a call that takes one. */
fun <T, V> KProperty1<T, V>.path(): MemberPath<T, V> = MemberPath(step(this))

infix fun <T, V> KProperty1<T, V>.eq(value: V): Filter<T> = Filter(CompareNode(step(this), "=", value))

infix fun <T, V> KProperty1<T, V>.ne(value: V): Filter<T> = Filter(CompareNode(step(this), "!=", value))

fun <T, V> KProperty1<T, V>.isNull(): Filter<T> = Filter(CompareNode(step(this), "=", null))

fun <T, V> KProperty1<T, V>.isNotNull(): Filter<T> = Filter(CompareNode(step(this), "!=", null))

infix fun <T, V> KProperty1<T, V>.isOneOf(values: Collection<V>): Filter<T> = Filter(OneOfNode(step(this), ArrayList<Any?>(values)))

infix fun <T, V : Comparable<V>> KProperty1<T, V?>.gt(value: V): Filter<T> = Filter(CompareNode(step(this), ">", value))

infix fun <T, V : Comparable<V>> KProperty1<T, V?>.ge(value: V): Filter<T> = Filter(CompareNode(step(this), ">=", value))

infix fun <T, V : Comparable<V>> KProperty1<T, V?>.lt(value: V): Filter<T> = Filter(CompareNode(step(this), "<", value))

infix fun <T, V : Comparable<V>> KProperty1<T, V?>.le(value: V): Filter<T> = Filter(CompareNode(step(this), "<=", value))

// LocalDate and LocalDateTime are comparable to a wider type than themselves, so `V : Comparable<V>` does not take them
@JvmName("gtDate") infix fun <T> KProperty1<T, LocalDate?>.gt(value: LocalDate): Filter<T> = Filter(CompareNode(step(this), ">", value))
@JvmName("geDate") infix fun <T> KProperty1<T, LocalDate?>.ge(value: LocalDate): Filter<T> = Filter(CompareNode(step(this), ">=", value))
@JvmName("ltDate") infix fun <T> KProperty1<T, LocalDate?>.lt(value: LocalDate): Filter<T> = Filter(CompareNode(step(this), "<", value))
@JvmName("leDate") infix fun <T> KProperty1<T, LocalDate?>.le(value: LocalDate): Filter<T> = Filter(CompareNode(step(this), "<=", value))
@JvmName("gtDateTime") infix fun <T> KProperty1<T, LocalDateTime?>.gt(value: LocalDateTime): Filter<T> = Filter(CompareNode(step(this), ">", value))
@JvmName("geDateTime") infix fun <T> KProperty1<T, LocalDateTime?>.ge(value: LocalDateTime): Filter<T> = Filter(CompareNode(step(this), ">=", value))
@JvmName("ltDateTime") infix fun <T> KProperty1<T, LocalDateTime?>.lt(value: LocalDateTime): Filter<T> = Filter(CompareNode(step(this), "<", value))
@JvmName("leDateTime") infix fun <T> KProperty1<T, LocalDateTime?>.le(value: LocalDateTime): Filter<T> = Filter(CompareNode(step(this), "<=", value))

infix fun <T> KProperty1<T, String?>.startsWith(value: String): Filter<T> = Filter(LikeNode(step(this), LikeShape.STARTS_WITH, value))

infix fun <T> KProperty1<T, String?>.endsWith(value: String): Filter<T> = Filter(LikeNode(step(this), LikeShape.ENDS_WITH, value))

@JvmName("containsText")
infix fun <T> KProperty1<T, String?>.contains(value: String): Filter<T> = Filter(LikeNode(step(this), LikeShape.CONTAINS, value))

fun <T> KProperty1<T, Boolean?>.isTrue(): Filter<T> = Filter(BooleanNode(step(this), true))

fun <T> KProperty1<T, Boolean?>.isFalse(): Filter<T> = Filter(BooleanNode(step(this), false))

infix fun <T, E> KProperty1<T, Iterable<E>?>.any(filter: Filter<E>): Filter<T> = Filter(AnyNode(step(this), filter.node))

@JvmName("anyOfArray")
infix fun <T, E> KProperty1<T, Array<E>?>.any(filter: Filter<E>): Filter<T> = Filter(AnyNode(step(this), filter.node))

fun <T, E> KProperty1<T, Iterable<E>?>.isNotEmpty(): Filter<T> = Filter(AnyNode(step(this), null))

infix fun <T, E> KProperty1<T, Iterable<E>?>.contains(value: E): Filter<T> = Filter(ContainsNode(step(this), value))

fun <T, V> KProperty1<T, V>.asc(): Ordering<T> = Ordering(step(this), false)

fun <T, V> KProperty1<T, V>.desc(): Ordering<T> = Ordering(step(this), true)

/** One member of a projection: `Summary::name from Target::name`. */
infix fun <R, V, T> KProperty1<R, V>.from(source: KProperty1<T, V>): Binding<R, T> = Binding(NamedStep(name), step(source))

/** One member of a projection from a nested member: `Label::zip from (Target::inner / Inner::zip)`. */
infix fun <R, V, T> KProperty1<R, V?>.from(source: MemberPath<T, V>): Binding<R, T> = Binding(NamedStep(name), source.steps)

// ---- nested members: Target::inner / Inner::number. The result is a MemberPath, invariant in its value ----

operator fun <T, M, V> KProperty1<T, M?>.div(next: KProperty1<M, V>): MemberPath<T, V> = MemberPath(step(this) + NamedStep(next.name))

operator fun <T, M, V> MemberPath<T, M?>.div(next: KProperty1<M, V>): MemberPath<T, V> = MemberPath(steps + NamedStep(next.name))

@JvmName("divNotNull")
operator fun <T, M : Any, V> MemberPath<T, M>.div(next: KProperty1<M, V>): MemberPath<T, V> = MemberPath(steps + NamedStep(next.name))

// ---- the operators of a composed path, bounded by its value type ----

infix fun <T, V : Comparable<V>> MemberPath<T, out V?>.gt(value: V): Filter<T> = Filter(CompareNode(steps, ">", value))

infix fun <T, V : Comparable<V>> MemberPath<T, out V?>.ge(value: V): Filter<T> = Filter(CompareNode(steps, ">=", value))

infix fun <T, V : Comparable<V>> MemberPath<T, out V?>.lt(value: V): Filter<T> = Filter(CompareNode(steps, "<", value))

infix fun <T, V : Comparable<V>> MemberPath<T, out V?>.le(value: V): Filter<T> = Filter(CompareNode(steps, "<=", value))

infix fun <T> MemberPath<T, out String?>.startsWith(value: String): Filter<T> = Filter(LikeNode(steps, LikeShape.STARTS_WITH, value))

infix fun <T> MemberPath<T, out String?>.endsWith(value: String): Filter<T> = Filter(LikeNode(steps, LikeShape.ENDS_WITH, value))

@JvmName("containsTextOfPath")
infix fun <T> MemberPath<T, out String?>.contains(value: String): Filter<T> = Filter(LikeNode(steps, LikeShape.CONTAINS, value))

@JvmName("isTrueOfPath")
fun <T> MemberPath<T, out Boolean?>.isTrue(): Filter<T> = Filter(BooleanNode(steps, true))

@JvmName("isFalseOfPath")
fun <T> MemberPath<T, out Boolean?>.isFalse(): Filter<T> = Filter(BooleanNode(steps, false))

@JvmName("anyOfPath")
infix fun <T, E> MemberPath<T, out Iterable<E>?>.any(filter: Filter<E>): Filter<T> = Filter(AnyNode(steps, filter.node))

@JvmName("containsOfPath")
infix fun <T, E> MemberPath<T, out Iterable<E>?>.contains(value: E): Filter<T> = Filter(ContainsNode(steps, value))

// ---- a Java class seen from Kotlin: its getters are function references ----

private fun step(getter: KFunction1<*, *>): List<PathStep> = listOf(MethodStep(null, getter.name))

/** This Java getter as a path: `JavaTarget::getInner.path() / …` is not offered; use the operators below or a string path. */
@JvmName("pathOfGetter")
fun <T, V> KFunction1<T, V>.path(): MemberPath<T, V> = MemberPath(step(this))

@JvmName("eqGetter")
infix fun <T, V> KFunction1<T, V>.eq(value: V): Filter<T> = Filter(CompareNode(step(this), "=", value))

@JvmName("neGetter")
infix fun <T, V> KFunction1<T, V>.ne(value: V): Filter<T> = Filter(CompareNode(step(this), "!=", value))

@JvmName("gtGetter")
infix fun <T, V : Comparable<V>> KFunction1<T, V?>.gt(value: V): Filter<T> = Filter(CompareNode(step(this), ">", value))

@JvmName("geGetter")
infix fun <T, V : Comparable<V>> KFunction1<T, V?>.ge(value: V): Filter<T> = Filter(CompareNode(step(this), ">=", value))

@JvmName("ltGetter")
infix fun <T, V : Comparable<V>> KFunction1<T, V?>.lt(value: V): Filter<T> = Filter(CompareNode(step(this), "<", value))

@JvmName("leGetter")
infix fun <T, V : Comparable<V>> KFunction1<T, V?>.le(value: V): Filter<T> = Filter(CompareNode(step(this), "<=", value))

@JvmName("startsWithGetter")
infix fun <T> KFunction1<T, String?>.startsWith(value: String): Filter<T> = Filter(LikeNode(step(this), LikeShape.STARTS_WITH, value))

@JvmName("anyGetter")
infix fun <T, E> KFunction1<T, Iterable<E>?>.any(filter: Filter<E>): Filter<T> = Filter(AnyNode(step(this), filter.node))

@JvmName("divGetter")
operator fun <T, M, V> KFunction1<T, M?>.div(next: KFunction1<M, V>): MemberPath<T, V> = MemberPath(step(this) + MethodStep(null, next.name))

@JvmName("divPathGetter")
operator fun <T, M, V> MemberPath<T, M?>.div(next: KFunction1<M, V>): MemberPath<T, V> = MemberPath(steps + MethodStep(null, next.name))
