package critterstack.weasel.tables.partitioning

import critterstack.weasel.SqlText
import critterstack.weasel.tables.Table

/** One hash partition, `FOR VALUES WITH (modulus m, remainder r)`: Weasel's `HashPartition`. */
class HashPartition(suffix: String, val modulus: Int, val remainder: Int) : Partition {
    /** The table suffix, lower-cased as Weasel stores it. Written as an identifier, so any text is safe. */
    val suffix: String = suffix.lowercase()

    override fun writeCreateStatement(writer: SqlText, parent: Table) {
        // IF NOT EXISTS: keep partition creation idempotent under concurrent schema application
        writer.append("create table if not exists ").appendIdentifier(partitionTableName(parent, suffix))
            .append(" partition of ").appendIdentifier(parent.identifier)
            .append(" for values with (modulus ").appendNumber(modulus.toLong())
            .append(", remainder ").appendNumber(remainder.toLong()).append(")")
            .appendFragment(parent.storageParameters.clause()).append(";").appendLine()
    }

    override fun equals(other: Any?): Boolean =
        other is HashPartition && other.suffix == suffix && other.modulus == modulus && other.remainder == remainder

    override fun hashCode(): Int = (suffix.hashCode() * 31 + modulus) * 31 + remainder

    override fun toString(): String = "Suffix: $suffix, Modulus: $modulus, Remainder: $remainder"

    companion object {
        /** Weasel's `HashPartition.Parse`: `FOR VALUES WITH (modulus 3, remainder 0)`. */
        @JvmStatic
        fun parse(suffix: String, expression: String): HashPartition {
            val (parts, _) = PartitionValue.parenthesizedLiterals(expression)
            fun number(keyword: String): Int {
                val part = parts.firstOrNull { it.trim().startsWith(keyword, ignoreCase = true) }
                    ?: throw IllegalArgumentException("No $keyword in hash partition bound: $expression")
                return part.trim().substring(keyword.length).trim().toInt()
            }
            return HashPartition(suffix, number("modulus"), number("remainder"))
        }
    }
}

/**
 * `PARTITION BY HASH`: Weasel's `HashPartitioning`. One partition per suffix; the modulus is the number of suffixes
 * and each partition's remainder is its position.
 */
open class HashPartitioning @JvmOverloads constructor(
    final override val columns: List<String>,
    suffixes: List<String> = emptyList(),
) : TablePartitioning {
    private val partitionList = ArrayList<HashPartition>()

    /**
     * The partition table suffixes. Setting them replaces the partitions: modulus = the count, remainder = the position.
     */
    var suffixes: List<String>
        get() = partitionList.map { it.suffix }
        set(value) {
            partitionList.clear()
            value.forEachIndexed { i, s -> partitionList.add(HashPartition(s, value.size, i)) }
        }

    val partitions: List<HashPartition> get() = partitionList

    init {
        this.suffixes = suffixes
    }

    override fun writeCreateStatement(writer: SqlText, parent: Table) {
        for (partition in partitionList) {
            partition.writeCreateStatement(writer, parent)
            writer.appendLine()
        }
    }

    override fun writePartitionBy(writer: SqlText) {
        writer.append(") PARTITION BY HASH (")
        writePartitionColumns(writer, columns)
    }

    override fun partitionTableNames(parent: Table): List<String> = partitionList.map { partitionTableName(parent, it.suffix).name.value }

    /** A partition read back from the database, in the order the catalog gave it (Weasel's `ReadPartitionsAsync`). */
    internal fun addReadPartition(partition: HashPartition) {
        partitionList.add(partition)
    }

    /**
     * Weasel's `CreateDelta`: other columns or any other partition set is a rebuild (a hash partitioning cannot be
     * changed in place). Both sides are sorted by modulus and remainder first: the catalog returns partitions in no
     * particular order.
     */
    override fun createDelta(parent: Table, actual: TablePartitioning): PartitionComparison {
        if (actual !is HashPartitioning || columns != actual.columns) return PartitionComparison.rebuild()
        val order = compareBy<HashPartition>({ it.modulus }, { it.remainder })
        return if (partitionList.sortedWith(order) == actual.partitionList.sortedWith(order)) PartitionComparison.NONE
        else PartitionComparison.rebuild()
    }
}
