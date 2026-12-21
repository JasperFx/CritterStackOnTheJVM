package critterstack.weasel.tables.partitioning

import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.tables.Table

/** PLACEHOLDER for the full port of Weasel's `RangePartitioning` (issue #5). Keep the constructor and the interface. */
open class RangePartitioning(final override val columns: List<String>) : TablePartitioning {
    override fun writePartitionBy(writer: SqlText) { writer.append(") PARTITION BY RANGE ("); writePartitionColumns(writer, columns) }
    override fun writeCreateStatement(writer: SqlText, parent: Table) {}
    override fun partitionTableNames(parent: Table): List<String> = emptyList()
}

/** PLACEHOLDER for the full port of Weasel's `ListPartitioning` (issue #5). */
open class ListPartitioning(final override val columns: List<String>) : TablePartitioning {
    override fun writePartitionBy(writer: SqlText) { writer.append(") PARTITION BY LIST ("); writePartitionColumns(writer, columns) }
    override fun writeCreateStatement(writer: SqlText, parent: Table) {}
    override fun partitionTableNames(parent: Table): List<String> = emptyList()
}

/** PLACEHOLDER for the full port of Weasel's `HashPartitioning` (issue #5). */
open class HashPartitioning(final override val columns: List<String>, val suffixes: List<String> = emptyList()) : TablePartitioning {
    override fun writePartitionBy(writer: SqlText) { writer.append(") PARTITION BY HASH ("); writePartitionColumns(writer, columns) }
    override fun writeCreateStatement(writer: SqlText, parent: Table) {}
    override fun partitionTableNames(parent: Table): List<String> = emptyList()
}

internal fun writePartitionColumns(writer: SqlText, columns: List<String>) {
    columns.forEachIndexed { i, c -> if (i > 0) writer.append(", "); writer.appendIdentifier(Identifier.of(c)) }
    writer.append(");").appendLine()
}
