package critterstack.weasel.tables

import critterstack.weasel.Identifier

/** An index a [Table] creates with itself: Weasel's `ITableIndex`. [IndexDefinition] is the PostgreSQL one. */
interface TableIndex {
    val name: Identifier

    /** `CREATE [UNIQUE] INDEX [CONCURRENTLY] … ON …`, for [parent]. */
    fun toCreateSql(parent: Table, concurrently: Boolean = true): String
}
