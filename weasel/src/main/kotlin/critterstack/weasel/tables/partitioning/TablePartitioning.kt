package critterstack.weasel.tables.partitioning

import critterstack.weasel.SqlText
import critterstack.weasel.tables.Table

/** How a [Table] is partitioned: Weasel's `IPartitionStrategy`, its DDL. */
interface TablePartitioning {
    /** The partition columns. */
    val columns: List<String>

    /** `) PARTITION BY …;` closing the parent table's CREATE TABLE. */
    fun writePartitionBy(writer: SqlText)

    /** The partitions' own CREATE TABLE … PARTITION OF statements, after the parent. */
    fun writeCreateStatement(writer: SqlText, parent: Table)

    /** The partition tables' names. */
    fun partitionTableNames(parent: Table): List<String>
}
