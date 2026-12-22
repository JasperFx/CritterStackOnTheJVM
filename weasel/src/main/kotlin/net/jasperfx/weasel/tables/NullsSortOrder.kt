package net.jasperfx.weasel.tables

/** Where a btree index sorts nulls: Weasel's `NullsSortOrder`. */
enum class NullsSortOrder {
    /** Not set: PostgreSQL's default for the sort order (last for ASC, first for DESC). */
    NONE,

    /** Nulls before non-nulls. */
    FIRST,

    /** Nulls after non-nulls. */
    LAST,
}
