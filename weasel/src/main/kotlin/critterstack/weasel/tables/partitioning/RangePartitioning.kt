package critterstack.weasel.tables.partitioning

import critterstack.weasel.SqlText
import critterstack.weasel.tables.Table

/**
 * One range partition, `FOR VALUES FROM (from) TO (to)`: Weasel's `RangePartition`. The bounds are values written
 * through the escape hatch (see [PartitionValue]), never SQL.
 */
class RangePartition(suffix: String, val from: PartitionValue, val to: PartitionValue) : Partition {
    /** Raw bounds, each through [PartitionValue.of]. */
    constructor(suffix: String, from: Any, to: Any) : this(suffix, PartitionValue.of(from), PartitionValue.of(to))

    /** The table suffix, lower-cased as Weasel stores it. Written as an identifier, so any text is safe. */
    val suffix: String = suffix.lowercase()

    override fun writeCreateStatement(writer: SqlText, parent: Table) {
        // IF NOT EXISTS: keep partition creation idempotent under concurrent schema application
        writer.append("CREATE TABLE IF NOT EXISTS ").appendIdentifier(partitionTableName(parent, suffix))
            .append(" PARTITION OF ").appendIdentifier(parent.identifier).append(" FOR VALUES FROM (")
        from.write(writer)
        writer.append(") TO (")
        to.write(writer)
        writer.append(")").appendFragment(parent.storageParameters.clause()).append(";").appendLine()
    }

    /** Equal when the suffix and both bounds match, the bounds compared normalized. */
    override fun equals(other: Any?): Boolean = other is RangePartition && other.suffix == suffix && other.from == from && other.to == to

    override fun hashCode(): Int = (suffix.hashCode() * 31 + from.hashCode()) * 31 + to.hashCode()

    override fun toString(): String = "Suffix: $suffix, From: $from, To: $to"
}

/** Supplies a [RangePartitioning]'s partitions at runtime: Weasel's `IRangePartitionManager`. */
fun interface RangePartitionManager {
    /** The partitions that should exist right now. */
    fun partitions(): List<RangePartition>
}

/** `PARTITION BY RANGE`: Weasel's `RangePartitioning`. Always has a `<table>_default` partition. */
open class RangePartitioning(final override val columns: List<String>) : TablePartitioning {
    private val rangeList = ArrayList<RangePartition>()

    /** The statically declared ranges. */
    val ranges: List<RangePartition> get() = rangeList

    /** The runtime manager owning the partition set (typically a [ManagedRangePartitions] window), if any. */
    var partitionManager: RangePartitionManager? = null
        private set

    /** Hand the partition set to a manager. Refused when ranges were already declared. */
    fun usePartitionManager(manager: RangePartitionManager): RangePartitioning {
        check(rangeList.isEmpty()) {
            "This table already declares the ranges ${rangeList.joinToString(", ") { it.suffix }}, which a partition manager would silently ignore. Remove the addRange() calls or the usePartitionManager() call."
        }
        partitionManager = manager
        return this
    }

    /** The partitions expected right now: the manager's when one is attached, otherwise the declared ranges. */
    fun expectedRanges(): List<RangePartition> = partitionManager?.partitions() ?: rangeList

    /** Another range, `<table>_<suffix>`, for raw bounds (each through [PartitionValue.of]). */
    fun <T : Any> addRange(suffix: String, from: T, to: T): RangePartitioning = addRange(RangePartition(suffix, from, to))

    /** Another range. Refused when a partition manager owns the set. */
    fun addRange(partition: RangePartition): RangePartitioning {
        check(partitionManager == null) {
            "This table's partitions are owned by a partition manager, so statically declared ranges would be silently ignored. Remove the usePartitionManager() call or the addRange() call."
        }
        rangeList.add(partition)
        return this
    }

    override fun writeCreateStatement(writer: SqlText, parent: Table) {
        for (partition in expectedRanges()) {
            partition.writeCreateStatement(writer, parent)
            writer.appendLine()
        }
        writeDefaultPartition(writer, parent)
    }

    override fun writePartitionBy(writer: SqlText) {
        writer.append(") PARTITION BY RANGE (")
        writePartitionColumns(writer, columns)
    }

    override fun partitionTableNames(parent: Table): List<String> = buildList {
        for (partition in expectedRanges()) add(partitionTableName(parent, partition.suffix).name.value)
        add(defaultPartitionName(parent.identifier).name.value)
    }
}
