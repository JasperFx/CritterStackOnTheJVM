package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.tables.Table

/** How a [Table] is partitioned: Weasel's `IPartitionStrategy`, its DDL. Deltas (`CreateDelta`) are issue #6. */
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

/** One partition of a partitioned table: Weasel's `IPartition`. */
interface Partition {
    /** `CREATE TABLE IF NOT EXISTS <parent>_<suffix> PARTITION OF <parent> FOR VALUES …;` */
    fun writeCreateStatement(writer: SqlText, parent: Table)
}

/**
 * The partition table of [parent] for [suffix]: `<parent name>_<suffix>` in the parent's schema, as Weasel and Marten
 * name it. Clipped to 63 bytes exactly as PostgreSQL clips an over-long name, so the name in the DDL is the one the
 * catalog holds. Every partition name, and [TablePartitioning.partitionTableNames], goes through here.
 */
fun partitionTableName(parent: Table, suffix: String): DbObjectName =
    DbObjectName(parent.identifier.schema, Identifier.ofTruncated(parent.identifier.name.value + "_" + suffix))

/** The default partition, `<parent>_default`. */
fun defaultPartitionName(parent: DbObjectName): DbObjectName =
    DbObjectName(parent.schema, Identifier.ofTruncated(parent.name.value + "_default"))

/**
 * Weasel's `WriteDefaultPartition(identifier)`: `CREATE TABLE IF NOT EXISTS <table>_default PARTITION OF <table> DEFAULT;`.
 * IF NOT EXISTS keeps partition creation idempotent under concurrent schema application.
 */
fun writeDefaultPartition(writer: SqlText, identifier: DbObjectName) {
    writer.append("CREATE TABLE IF NOT EXISTS ").appendIdentifier(defaultPartitionName(identifier))
        .append(" PARTITION OF ").appendIdentifier(identifier).append(" DEFAULT;").appendLine()
}

/** Weasel's `WriteDefaultPartition(table)`: the default partition, carrying the table's storage parameters. */
fun writeDefaultPartition(writer: SqlText, parent: Table) {
    writer.append("CREATE TABLE IF NOT EXISTS ").appendIdentifier(defaultPartitionName(parent.identifier))
        .append(" PARTITION OF ").appendIdentifier(parent.identifier).append(" DEFAULT")
        .appendFragment(parent.storageParameters.clause()).append(";").appendLine()
}

/** `col, col);` and a line break, every column through [Identifier]. */
internal fun writePartitionColumns(writer: SqlText, columns: List<String>) {
    columns.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendIdentifier(Identifier.of(c)) }
    writer.append(");").appendLine()
}
