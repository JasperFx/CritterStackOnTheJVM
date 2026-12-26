package net.jasperfx.marten.query

/**
 * A where clause over documents of [T]: what Marten parses out of a `Where(x => …)` expression. It holds what the
 * caller wrote and no SQL; the query turns it into Marten's filters when it is built.
 */
class Filter<T> internal constructor(internal val node: FilterNode) {
    infix fun and(other: Filter<T>): Filter<T> = Filter(AndNode(listOf(node, other.node)))

    infix fun or(other: Filter<T>): Filter<T> = Filter(OrNode(listOf(node, other.node)))

    /** Kotlin's `!filter`, Java's `filter.not()`. */
    operator fun not(): Filter<T> = Filter(NotNode(node))
}

internal sealed class FilterNode

/** `member <op> value`; a null value with `=` or `!=` is a null test. */
internal class CompareNode(val path: List<PathStep>, val op: String, val value: Any?) : FilterNode()

internal class BooleanNode(val path: List<PathStep>, val expected: Boolean) : FilterNode()

internal class OneOfNode(val path: List<PathStep>, val values: List<Any?>) : FilterNode()

internal enum class LikeShape { STARTS_WITH, ENDS_WITH, CONTAINS }

internal class LikeNode(val path: List<PathStep>, val shape: LikeShape, val value: String) : FilterNode()

/** `collection.any(filter)`; with no filter, "has an element". */
internal class AnyNode(val path: List<PathStep>, val filter: FilterNode?) : FilterNode()

internal class ContainsNode(val path: List<PathStep>, val value: Any?) : FilterNode()

internal class AndNode(val children: List<FilterNode>) : FilterNode()

internal class OrNode(val children: List<FilterNode>) : FilterNode()

internal class NotNode(val child: FilterNode) : FilterNode()
