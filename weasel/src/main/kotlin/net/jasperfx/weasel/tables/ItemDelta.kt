package net.jasperfx.weasel.tables

/** One item that is in both the model and the database, but differently: Weasel's `Change<T>`. */
class Change<T>(val expected: T, val actual: T) {
    override fun toString(): String = "Change(expected=$expected, actual=$actual)"
}

/**
 * The difference between the expected and actual items of one kind on a table (columns, indexes, foreign keys, check
 * constraints): Weasel's `ItemDelta<T>`. Items pair by name, case-insensitively, because PostgreSQL folds unquoted
 * identifiers: an expected case-preserved `Id` pairs with the catalog's `Id` or `id`. A side that holds two names
 * differing only in case cannot be paired and is refused (weasel#224), as Weasel's dictionary refuses it.
 */
class ItemDelta<T> private constructor(
    private val missingItems: MutableList<T>,
    private val extraItems: MutableList<T>,
    private val matchedItems: MutableList<T>,
    private val differentItems: MutableList<Change<T>>,
) {
    /**
     * Pair [expectedItems] with [actualItems] by [nameOf]; a pair is matched when [comparison] says so (by default
     * `equals`), different otherwise. Matched holds the actual item.
     */
    @JvmOverloads
    constructor(
        expectedItems: Iterable<T>,
        actualItems: Iterable<T>,
        nameOf: (T) -> String,
        comparison: (T, T) -> Boolean = { expected, actual -> expected == actual },
    ) : this(ArrayList(), ArrayList(), ArrayList(), ArrayList()) {
        val expecteds = byName(expectedItems, nameOf, "expected")
        val actuals = byName(actualItems, nameOf, "actual")
        for (actual in actualItems) {
            val expected = expecteds[nameOf(actual).lowercase()]
            when {
                expected == null -> extraItems += actual
                comparison(expected, actual) -> matchedItems += actual
                else -> differentItems += Change(expected, actual)
            }
        }
        for (expected in expectedItems) if (nameOf(expected).lowercase() !in actuals) missingItems += expected
    }

    val missing: List<T> get() = missingItems
    val extras: List<T> get() = extraItems
    val matched: List<T> get() = matchedItems
    val different: List<Change<T>> get() = differentItems

    fun hasChanges(): Boolean = differentItems.isNotEmpty() || extraItems.isNotEmpty() || missingItems.isNotEmpty()

    /** UPDATE when anything is missing, extra or different, otherwise NONE. */
    fun difference(): net.jasperfx.weasel.schema.SchemaPatchDifference =
        if (hasChanges()) net.jasperfx.weasel.schema.SchemaPatchDifference.UPDATE else net.jasperfx.weasel.schema.SchemaPatchDifference.NONE

    companion object {
        /**
         * Everything expected is missing: the delta of a table that is not in the database (weasel#658). Not paired,
         * so a new table may still declare two names that differ only in case.
         */
        @JvmStatic
        fun <T> allMissing(expectedItems: Iterable<T>): ItemDelta<T> =
            ItemDelta(expectedItems.toMutableList(), ArrayList(), ArrayList(), ArrayList())

        private fun <T> byName(items: Iterable<T>, nameOf: (T) -> String, side: String): Map<String, T> {
            val map = HashMap<String, T>()
            for (item in items) {
                val key = nameOf(item).lowercase()
                require(map.put(key, item) == null) {
                    "The $side side holds two items named '${nameOf(item)}' ignoring case, which cannot be paired with the other side"
                }
            }
            return map
        }
    }
}
