package net.jasperfx.weasel.tables

/** The direction a btree index sorts a column or expression: Weasel's `SortOrder`. */
enum class SortOrder {
    /** Smallest to largest, PostgreSQL's default. */
    ASC,

    /** Largest to smallest. */
    DESC,
}
