package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.tables.Table

/** How a [Table] is partitioned: Weasel's `IPartitionStrategy`: its DDL, and (issue #6) its delta against the database. */
interface TablePartitioning {
    /** The partition columns. */
    val columns: List<String>

    /** `) PARTITION BY …;` closing the parent table's CREATE TABLE. */
    fun writePartitionBy(writer: SqlText)

    /** The partitions' own CREATE TABLE … PARTITION OF statements, after the parent. */
    fun writeCreateStatement(writer: SqlText, parent: Table)

    /** The partition tables' names. */
    fun partitionTableNames(parent: Table): List<String>

    /**
     * This (expected) partitioning against [actual], read back from the database: Weasel's `CreateDelta`. NONE,
     * UPDATE with the partitions to add ([PartitionComparison.missing]), or REBUILD. Another strategy is always a
     * rebuild; a partitioning that cannot be compared (a test stub) is one too.
     */
    fun createDelta(parent: Table, actual: TablePartitioning): PartitionComparison = PartitionComparison.rebuild()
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

/**
 * Weasel's `GetSuffixName`: the suffix of a partition table named `<parent>_<suffix>`; a name that does not start
 * with the parent's comes back whole, less any leading `_`.
 */
fun suffixName(parent: DbObjectName, partitionTableName: String): String {
    val parentName = parent.name.value
    val suffix = if (partitionTableName.startsWith(parentName)) partitionTableName.substring(parentName.length) else partitionTableName
    return suffix.trimStart('_')
}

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
