package critterstack.weasel.tables.partitioning

import critterstack.weasel.CommandBuilder
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.tables.Table

/**
 * The issue #6 seam between the table delta and partitioning. `Table.configureQueryCommand` calls
 * [configureQueryCommand], which appends exactly ONE statement; `Table.createDelta` calls [read] for that one result
 * set, then [compare]. PLACEHOLDER: the indexes/partitioning port of #6 replaces the bodies (Weasel's
 * `Table.FetchExisting` partition reading and the partition half of `TableDelta`).
 */
object PartitionIntrospection {
    /** Append one statement reading the table's partitioning (strategy, columns, partitions). */
    @JvmStatic
    fun configureQueryCommand(builder: CommandBuilder, table: Table) {
        builder.append("select null::text where false")
    }

    /** Read that statement's one result set into the actual table's partitioning, or null when it is not partitioned. */
    @JvmStatic
    fun read(results: IntrospectionResults, table: Table): TablePartitioning? {
        results.next().close()
        return null
    }

    /** Compare expected and actual partitioning. */
    @JvmStatic
    fun compare(expected: Table, actual: Table): PartitionComparison = PartitionComparison.NONE
}

/**
 * The partition half of a table delta. NONE: nothing to do. UPDATE: [writeUpdate] adds or drops partitions in
 * place. REBUILD: the table must be rebuilt (a strategy or column change). PLACEHOLDER shape: the port may extend it.
 */
open class PartitionComparison(val kind: Kind) {
    enum class Kind { NONE, UPDATE, REBUILD }

    open fun writeUpdate(writer: critterstack.weasel.SqlText, table: Table) {}

    open fun writeRollback(writer: critterstack.weasel.SqlText, table: Table) {}

    companion object {
        @JvmField
        val NONE = PartitionComparison(Kind.NONE)
    }
}
