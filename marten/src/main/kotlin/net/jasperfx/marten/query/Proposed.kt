@file:JvmName("ProposedPaths")
@file:OptIn(ProposedQueryApi::class)

package net.jasperfx.marten.query

import kotlin.reflect.KProperty1

/**
 * Marks a call the query DSL spike (issue #28) **proposes and did not build**: it is declared so that the form can
 * be compiled from Kotlin and from Java, and **every call is refused** with an [UnsupportedOperationException]. The
 * forms are the ones `docs/spikes/query-dsl/LINQ_TRANSLATION.md` gives for the shapes of the shared LINQ compliance
 * suites that are outside the spike's slice.
 *
 * Kotlin code has to opt in to compile such a call; Java has no such check and meets the refusal when it runs.
 */
@RequiresOptIn(message = "Proposed by the query DSL spike and not built: the call is refused when it runs", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@MustBeDocumented
annotation class ProposedQueryApi

/** The refusal of a proposed call. The message names the call and never a value. */
internal fun proposed(call: String): Nothing =
    throw UnsupportedOperationException("Proposed by the query DSL spike and not built (docs/spikes/query-dsl/LINQ_TRANSLATION.md): $call")

// ------------------------------------------------------------------ the element of a collection of scalars

/** In `any` and `all` over a collection of scalars, the element itself: `Target::numbers any (element<Int>() gt 3)`. */
@ProposedQueryApi
fun <E> element(): MemberPath<E, E> = proposed("element()")

// ------------------------------------------------------------------ grouping

/**
 * What a grouped query can read beside its keys: Marten's `g.Count()`, `g.Sum(x => x.Member)` and the rest. Each is
 * a path, so it is filtered, ordered and bound as a member is.
 */
@ProposedQueryApi
class GroupScope<T : Any> internal constructor() {
    fun count(): ComparablePath<T, Long> = proposed("count() of a group")

    /** Marten's `g.Count(x => …)`. */
    fun count(filter: Filter<in T>): ComparablePath<T, Long> = proposed("count(filter) of a group")

    fun <V : Number> sum(member: MemberPath<in T, V>): ComparablePath<T, V> = proposed("sum(member) of a group")

    fun <V> min(member: MemberPath<in T, V>): ComparablePath<T, V> = proposed("min(member) of a group")

    fun <V> max(member: MemberPath<in T, V>): ComparablePath<T, V> = proposed("max(member) of a group")

    fun average(member: MemberPath<in T, out Number>): ComparablePath<T, Double> = proposed("average(member) of a group")

    // the same for a Kotlin property reference
    fun <V : Number> sum(member: KProperty1<in T, V?>): ComparablePath<T, V> = proposed("sum(member) of a group")

    fun <V> min(member: KProperty1<in T, V?>): ComparablePath<T, V> = proposed("min(member) of a group")

    fun <V> max(member: KProperty1<in T, V?>): ComparablePath<T, V> = proposed("max(member) of a group")

    fun average(member: KProperty1<in T, Number?>): ComparablePath<T, Double> = proposed("average(member) of a group")
}

/**
 * Marten's `GroupBy(x => x.Key)`: what [DocumentQuery.groupBy] answers. A key is named by its member, as in the
 * call that grouped; an aggregate is read from the [GroupScope] a callback is handed.
 */
@ProposedQueryApi
class GroupedQuery<T : Any> internal constructor() {
    /** Marten's `Where` after a `GroupBy`: a HAVING over the group's aggregates. */
    fun having(filter: (GroupScope<T>) -> Filter<T>): GroupedQuery<T> = proposed("having(…)")

    /** Orders the groups by keys. */
    @SafeVarargs
    fun orderBy(vararg keys: Ordering<in T>): GroupedQuery<T> = proposed("orderBy(keys) of groups")

    /** Orders the groups by aggregates. */
    fun orderBy(aggregates: (GroupScope<T>) -> List<Ordering<T>>): GroupedQuery<T> = proposed("orderBy(aggregates) of groups")

    fun skip(count: Int): GroupedQuery<T> = proposed("skip of groups")

    fun take(count: Int): GroupedQuery<T> = proposed("take of groups")

    /** One row per group, made of keys and aggregates. */
    fun <R : Any> select(resultType: Class<R>, bindings: (GroupScope<T>) -> List<Binding<R, in T>>): ProjectedQuery<R> = proposed("select(type, …) of groups")

    /** One key, or one aggregate, per group. */
    fun <V : Any> select(value: (GroupScope<T>) -> MemberPath<in T, V>): ProjectedQuery<V> = proposed("select(value) of groups")

    /** The key of each group. */
    fun <V : Any> select(key: MemberPath<in T, V>): ProjectedQuery<V> = proposed("select(key) of groups")

    /** The key of each group, for a Kotlin property reference. */
    fun <V : Any> select(key: KProperty1<in T, V?>): ProjectedQuery<V> = proposed("select(key) of groups")
}

// ------------------------------------------------------------------ joins

/** The two sides of a join. A member is named with its side, since a join of a type with itself has two of each. */
@ProposedQueryApi
class JoinScope<L : Any, R : Any> internal constructor() {
    fun <V> left(member: MemberPath<in L, V>): MemberPath<Joined<L, R>, V> = proposed("left(member)")

    fun <V> right(member: MemberPath<in R, V>): MemberPath<Joined<L, R>, V> = proposed("right(member)")

    fun <V> left(member: KProperty1<in L, V>): MemberPath<Joined<L, R>, V> = proposed("left(member)")

    fun <V> right(member: KProperty1<in R, V>): MemberPath<Joined<L, R>, V> = proposed("right(member)")

    /** The whole document of a side, for a projection that holds it. */
    fun left(): MemberPath<Joined<L, R>, L> = proposed("left()")

    fun right(): MemberPath<Joined<L, R>, R> = proposed("right()")
}

/** One row of a join: both documents. In a left join [right] can be null, in a right join [left]. */
@ProposedQueryApi
class Joined<L, R> internal constructor(val left: L?, val right: R?)

/** Marten's `Join`, `LeftJoin` and `RightJoin` (and `GroupJoin` with `SelectMany`): what [DocumentQuery.join] answers. */
@ProposedQueryApi
class JoinedQuery<L : Any, R : Any> internal constructor() {
    /** A filter over the joined rows. */
    fun where(filter: (JoinScope<L, R>) -> Filter<Joined<L, R>>): JoinedQuery<L, R> = proposed("where(…) of a join")

    fun orderBy(orderings: (JoinScope<L, R>) -> List<Ordering<Joined<L, R>>>): JoinedQuery<L, R> = proposed("orderBy(…) of a join")

    fun skip(count: Int): JoinedQuery<L, R> = proposed("skip of a join")

    fun take(count: Int): JoinedQuery<L, R> = proposed("take of a join")

    fun <P : Any> select(resultType: Class<P>, bindings: (JoinScope<L, R>) -> List<Binding<P, Joined<L, R>>>): ProjectedQuery<P> = proposed("select(type, …) of a join")

    fun <V : Any> select(value: (JoinScope<L, R>) -> MemberPath<Joined<L, R>, V>): ProjectedQuery<V> = proposed("select(value) of a join")

    /** Both documents of each row. */
    fun toList(): List<Joined<L, R>> = proposed("toList() of a join")

    fun count(): Long = proposed("count() of a join")

    fun any(): Boolean = proposed("any() of a join")

    fun <V : Number> sum(value: (JoinScope<L, R>) -> MemberPath<Joined<L, R>, V>): V = proposed("sum(…) of a join")
}

// ------------------------------------------------------------------ Kotlin: the proposed forms on a property reference

/** `x.A == x.B`. Not an overload of `eq`: with one, `eq(null)` does not compile in Java (ambiguous, measured). */
@ProposedQueryApi infix fun <T, V> KProperty1<T, V>.eqMember(other: KProperty1<T, V>): Filter<T> = proposed("eqMember")
@ProposedQueryApi infix fun <T, V> KProperty1<T, V>.neMember(other: KProperty1<T, V>): Filter<T> = proposed("neMember")
@ProposedQueryApi infix fun <T, V : Comparable<V>> KProperty1<T, V?>.gtMember(other: KProperty1<T, V?>): Filter<T> = proposed("gtMember")
@ProposedQueryApi infix fun <T, V : Comparable<V>> KProperty1<T, V?>.ltMember(other: KProperty1<T, V?>): Filter<T> = proposed("ltMember")

// arithmetic: a computed value is a path, so it is compared, ordered and projected as a member is
@ProposedQueryApi operator fun <T, V : Number> KProperty1<T, V?>.rem(divisor: V): MemberPath<T, V> = proposed("member % value")
@ProposedQueryApi operator fun <T, V : Number> KProperty1<T, V?>.plus(value: V): MemberPath<T, V> = proposed("member + value")
@ProposedQueryApi operator fun <T, V : Number> KProperty1<T, V?>.minus(value: V): MemberPath<T, V> = proposed("member - value")
@ProposedQueryApi operator fun <T, V : Number> KProperty1<T, V?>.times(value: V): MemberPath<T, V> = proposed("member * value")
@ProposedQueryApi infix fun <T, V : Number> KProperty1<T, V?>.dividedBy(value: V): MemberPath<T, V> = proposed("member dividedBy value")
@ProposedQueryApi operator fun <T, V : Number> KProperty1<T, V?>.unaryMinus(): MemberPath<T, V> = proposed("-member")
@JvmName("plusMember") @ProposedQueryApi operator fun <T, V : Number> KProperty1<T, V?>.plus(other: KProperty1<T, V?>): MemberPath<T, V> = proposed("member + member")
@JvmName("minusMember") @ProposedQueryApi operator fun <T, V : Number> KProperty1<T, V?>.minus(other: KProperty1<T, V?>): MemberPath<T, V> = proposed("member - member")
@JvmName("minusPath") @ProposedQueryApi operator fun <T, V : Number> KProperty1<T, V?>.minus(other: MemberPath<T, V>): MemberPath<T, V> = proposed("member - path")
@JvmName("remOfPath") @ProposedQueryApi operator fun <T, V : Number> MemberPath<T, V>.rem(divisor: V): MemberPath<T, V> = proposed("path % value")
@JvmName("plusOfPath") @ProposedQueryApi operator fun <T, V : Number> MemberPath<T, V>.plus(value: V): MemberPath<T, V> = proposed("path + value")
@JvmName("timesOfPath") @ProposedQueryApi operator fun <T, V : Number> MemberPath<T, V>.times(value: V): MemberPath<T, V> = proposed("path * value")
@JvmName("unaryMinusOfPath") @ProposedQueryApi operator fun <T, V : Number> MemberPath<T, V>.unaryMinus(): MemberPath<T, V> = proposed("-path")

// strings
@ProposedQueryApi fun <T> KProperty1<T, String?>.lower(): MemberPath<T, String> = proposed("lower()")
@ProposedQueryApi fun <T> KProperty1<T, String?>.upper(): MemberPath<T, String> = proposed("upper()")
@ProposedQueryApi fun <T> KProperty1<T, String?>.trim(): MemberPath<T, String> = proposed("trim()")
@ProposedQueryApi val <T> KProperty1<T, String?>.length: MemberPath<T, Int> get() = proposed("length")
@ProposedQueryApi fun <T> KProperty1<T, String?>.isNullOrEmpty(): Filter<T> = proposed("isNullOrEmpty()")
@ProposedQueryApi fun <T> KProperty1<T, String?>.isNullOrBlank(): Filter<T> = proposed("isNullOrBlank()")
@ProposedQueryApi fun <T> KProperty1<T, String?>.startsWith(value: String, ignoreCase: Boolean): Filter<T> = proposed("startsWith(value, ignoreCase)")
@ProposedQueryApi fun <T> KProperty1<T, String?>.endsWith(value: String, ignoreCase: Boolean): Filter<T> = proposed("endsWith(value, ignoreCase)")
@JvmName("containsTextIgnoringCase")
@ProposedQueryApi fun <T> KProperty1<T, String?>.contains(value: String, ignoreCase: Boolean): Filter<T> = proposed("contains(value, ignoreCase)")
@ProposedQueryApi infix fun <T> KProperty1<T, String?>.eqIgnoreCase(value: String): Filter<T> = proposed("eqIgnoreCase")
@JvmName("lowerOfPath") @ProposedQueryApi fun <T> MemberPath<T, String>.lower(): MemberPath<T, String> = proposed("lower()")
@JvmName("upperOfPath") @ProposedQueryApi fun <T> MemberPath<T, String>.upper(): MemberPath<T, String> = proposed("upper()")
@ProposedQueryApi val <T> MemberPath<T, String>.length: MemberPath<T, Int> @JvmName("lengthOfPath") get() = proposed("length")
/** `x.A + x.B` over strings and numbers. */
@ProposedQueryApi fun <T> concat(vararg parts: Any): MemberPath<T, String> = proposed("concat(…)")
/** `x.Number.ToString()`. */
@ProposedQueryApi fun <T, V : Number> KProperty1<T, V?>.asText(): MemberPath<T, String> = proposed("asText()")

// collections
@ProposedQueryApi val <T> KProperty1<T, Iterable<*>?>.size: MemberPath<T, Int> get() = proposed("size")
@ProposedQueryApi val <T> KProperty1<T, Array<*>?>.size: MemberPath<T, Int> @JvmName("sizeOfArray") get() = proposed("size")
@ProposedQueryApi fun <T, E> KProperty1<T, Iterable<E>?>.isEmpty(): Filter<T> = proposed("isEmpty()")
@ProposedQueryApi infix fun <T, E> KProperty1<T, Iterable<E>?>.all(filter: Filter<E>): Filter<T> = proposed("all(filter)")
@ProposedQueryApi fun <T, E> KProperty1<T, Iterable<E>?>.count(filter: Filter<E>): MemberPath<T, Int> = proposed("count(filter)")
@ProposedQueryApi operator fun <T, E> KProperty1<T, Iterable<E>?>.get(index: Int): MemberPath<T, E> = proposed("member[index]")
@JvmName("getOfArray") @ProposedQueryApi operator fun <T, E> KProperty1<T, Array<E>?>.get(index: Int): MemberPath<T, E> = proposed("member[index]")
@JvmName("getOfPath") @ProposedQueryApi operator fun <T, E> MemberPath<T, out Iterable<E>>.get(index: Int): MemberPath<T, E> = proposed("path[index]")

// the parts of a date or a time
@ProposedQueryApi val <T> KProperty1<T, java.time.temporal.Temporal?>.year: MemberPath<T, Int> get() = proposed("year")
@ProposedQueryApi val <T> KProperty1<T, java.time.temporal.Temporal?>.month: MemberPath<T, Int> get() = proposed("month")
@ProposedQueryApi val <T> KProperty1<T, java.time.temporal.Temporal?>.day: MemberPath<T, Int> get() = proposed("day")
@ProposedQueryApi val <T> KProperty1<T, java.time.temporal.Temporal?>.hour: MemberPath<T, Int> get() = proposed("hour")
@ProposedQueryApi val <T> KProperty1<T, java.time.temporal.Temporal?>.minute: MemberPath<T, Int> get() = proposed("minute")
@ProposedQueryApi val <T> KProperty1<T, java.time.temporal.Temporal?>.second: MemberPath<T, Int> get() = proposed("second")

// joins: the key of each side
@ProposedQueryApi
fun <L : Any, R : Any, K> DocumentQuery<L>.join(other: DocumentQuery<R>, leftKey: KProperty1<in L, K?>, rightKey: KProperty1<in R, K?>): JoinedQuery<L, R> = proposed("join")

@ProposedQueryApi
fun <L : Any, R : Any, K> DocumentQuery<L>.leftJoin(other: DocumentQuery<R>, leftKey: KProperty1<in L, K?>, rightKey: KProperty1<in R, K?>): JoinedQuery<L, R> = proposed("leftJoin")

@ProposedQueryApi
fun <L : Any, R : Any, K> DocumentQuery<L>.rightJoin(other: DocumentQuery<R>, leftKey: KProperty1<in L, K?>, rightKey: KProperty1<in R, K?>): JoinedQuery<L, R> = proposed("rightJoin")
