package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.Table

/**
 * One list partition, `FOR VALUES IN (…)`: Weasel's `ListPartition`. The [values] are values, not SQL: each is written
 * through the escape hatch (see [PartitionValue]), so a tenant id is safe whatever it holds.
 */
class ListPartition(suffix: String, values: List<PartitionValue>) : Partition {
    /** Raw values, each through [PartitionValue.of]: `ListPartition("admin", "admin")`, `ListPartition("twenties", 20, 21)`. */
    constructor(suffix: String, vararg values: Any) : this(suffix, PartitionValue.all(values))

    /** The table suffix, sanitized to `[a-z0-9_]` (see [sanitizeSuffix]). */
    val suffix: String = sanitizeSuffix(suffix)

    /** The partition's values, exactly as given (a tenant id keeps its `-`, `'` or `;`). */
    val values: List<PartitionValue> = values.toList()

    override fun writeCreateStatement(writer: SqlText, parent: Table) {
        // IF NOT EXISTS: concurrent schema appliers (tenant provisioning racing an async daemon's storage check) may
        // both compute the same missing partition; creation must be idempotent
        writer.append("CREATE TABLE IF NOT EXISTS ").appendIdentifier(partitionTableName(parent, suffix))
            .append(" partition of ").appendIdentifier(parent.identifier).append(" for values in (")
        values.forEachIndexed { i, v -> if (i > 0) writer.append(", "); v.write(writer) }
        writer.append(")").appendFragment(parent.storageParameters.clause()).append(";").appendLine()
    }

    /** Equal when the suffix and the values match, the values compared normalized (an int 20 equals the text 20). */
    override fun equals(other: Any?): Boolean = other is ListPartition && other.suffix == suffix && other.values == values

    override fun hashCode(): Int = values.hashCode() * 31 + suffix.hashCode()

    override fun toString(): String = "Values: ${values.joinToString(", ")}, Suffix: $suffix"

    companion object {
        /**
         * Weasel's `ListPartition.Parse`: a partition read back from the catalog, its suffix taken from the table name
         * and its values from `FOR VALUES IN (…)` (each through [PartitionValue.fromSqlLiteral]).
         */
        @JvmStatic
        fun parse(parent: DbObjectName, partitionTableName: String, postgresExpression: String): ListPartition =
            ListPartition(suffixName(parent, partitionTableName), PartitionValue.parenthesizedLiterals(postgresExpression).first.map { PartitionValue.fromSqlLiteral(it) })

        /**
         * Weasel's `SanitizeSuffix`: lower-cased, every character outside `[a-z0-9_]` replaced by `_`. Tenant ids are
         * used directly as suffixes and can hold `-` and worse; the partition VALUES keep the exact tenant id, so
         * routing is unaffected. Idempotent. Distinct suffixes that sanitize alike (`a-b`, `a_b`) share one partition
         * table. The name is written through an identifier anyway, so this is naming, not the safety boundary.
         */
        @JvmStatic
        fun sanitizeSuffix(suffix: String): String {
            val lower = suffix.lowercase()
            val sb = StringBuilder(lower.length)
            for (c in lower) sb.append(if (c in 'a'..'z' || c in '0'..'9' || c == '_') c else '_')
            return sb.toString()
        }
    }
}

/** Supplies a [ListPartitioning]'s partitions at runtime: Weasel's `IListPartitionManager`. */
fun interface ListPartitionManager {
    /** The partitions that should exist right now. */
    fun partitions(): List<ListPartition>
}

/** `PARTITION BY LIST`: Weasel's `ListPartitioning`. */
open class ListPartitioning(final override val columns: List<String>) : TablePartitioning {
    private val partitionList = ArrayList<ListPartition>()

    /** The statically declared partitions. */
    val partitions: List<ListPartition> get() = partitionList

    /** Whether a `<table>_default` partition catches every other value. On by default. */
    var enableDefaultPartition: Boolean = true

    /** The runtime manager owning the partition set, if any. */
    var partitionManager: ListPartitionManager? = null
        private set

    /** On a partitioning read back from the database: whether it has a DEFAULT partition. Weasel's `HasExistingDefault`. */
    var hasExistingDefault: Boolean = false
        internal set

    /**
     * Hand the partition set to a manager. Refused when partitions were already declared (the manager would silently
     * ignore them), and turns the default partition off: the manager owns the whole set.
     */
    fun usePartitionManager(manager: ListPartitionManager): ListPartitioning {
        check(partitionList.isEmpty()) {
            "This table already declares the partitions ${partitionList.joinToString(", ") { it.suffix }}, which a partition manager would silently ignore. Remove the addPartition() calls or the usePartitionManager() call."
        }
        enableDefaultPartition = false
        partitionManager = manager
        return this
    }

    /** The partitions expected right now: the manager's when one is attached, otherwise the declared ones. */
    fun expectedPartitions(): List<ListPartition> = partitionManager?.partitions() ?: partitionList

    /** Another partition, `<table>_<suffix>`, for raw [values] (each through [PartitionValue.of]). */
    fun addPartition(suffix: String, vararg values: Any): ListPartitioning = addPartition(ListPartition(suffix, *values))

    /** Another partition. Refused when a partition manager owns the set. */
    fun addPartition(partition: ListPartition): ListPartitioning {
        check(partitionManager == null) {
            "This table's partitions are owned by a partition manager, so statically declared partitions would be silently ignored. Remove the usePartitionManager() call or the addPartition() call."
        }
        partitionList.add(partition)
        return this
    }

    /**
     * A partition whose values are SQL literals as PostgreSQL echoes them (`'admin'`, `'20'`): Weasel's
     * `AddPartitionWithSqlLiterals`, the read-back path. Each literal is read into a value
     * ([PartitionValue.fromSqlLiteral]); not guarded against a manager, as in Weasel.
     */
    internal fun addPartitionWithSqlLiterals(suffix: String, vararg sqlLiterals: String): ListPartitioning {
        partitionList.add(ListPartition(suffix, sqlLiterals.map { PartitionValue.fromSqlLiteral(it) }))
        return this
    }

    /** A partition read back from the database. */
    internal fun addReadPartition(partition: ListPartition) {
        partitionList.add(partition)
    }

    /**
     * Weasel's `CreateDelta`. Other columns: rebuild. [Table.ignorePartitionsInMigration]: none. The same partitions
     * (by suffix and values): none. Partitions in the database that are no longer expected: rebuild. Otherwise the
     * missing ones are added in place (UPDATE).
     */
    override fun createDelta(parent: Table, actual: TablePartitioning): PartitionComparison {
        if (actual !is ListPartitioning) return PartitionComparison.rebuild()
        val partitions = expectedPartitions()
        if (columns != actual.columns) return PartitionComparison.rebuild()
        if (parent.ignorePartitionsInMigration) return PartitionComparison.NONE

        if (partitions.sortedBy { it.suffix } == actual.partitionList.sortedBy { it.suffix }) return PartitionComparison.NONE

        // More partitions in the database than expected, or one no longer expected: a rebalance
        if (actual.partitionList.size > partitions.size) return PartitionComparison.rebuild()
        if (actual.partitionList.any { it !in partitions }) return PartitionComparison.rebuild()

        val missing = partitions.filter { it !in actual.partitionList }
        return if (missing.isNotEmpty()) PartitionComparison.additive(missing) else PartitionComparison.rebuild()
    }

    /** No default partition. */
    fun disableDefaultPartition(): ListPartitioning {
        enableDefaultPartition = false
        return this
    }

    override fun writeCreateStatement(writer: SqlText, parent: Table) {
        for (partition in expectedPartitions()) {
            partition.writeCreateStatement(writer, parent)
            writer.appendLine()
        }
        if (enableDefaultPartition) writeDefaultPartition(writer, parent)
    }

    override fun writePartitionBy(writer: SqlText) {
        writer.append(") PARTITION BY LIST (")
        writePartitionColumns(writer, columns)
    }

    override fun partitionTableNames(parent: Table): List<String> = buildList {
        for (partition in expectedPartitions()) add(partitionTableName(parent, partition.suffix).name.value)
        if (enableDefaultPartition) add(defaultPartitionName(parent.identifier).name.value)
    }
}
