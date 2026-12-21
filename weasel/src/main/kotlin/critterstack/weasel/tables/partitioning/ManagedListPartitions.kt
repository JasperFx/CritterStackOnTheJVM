package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.tables.Table

/**
 * Tenant list partitions driven by a registry table: the self-contained half of Weasel's `ManagedListPartitions`.
 * Attach it with `table.partitionByList("tenant_id").usePartitionManager(manager)`; the table's DDL then carries one
 * partition per suffix, holding every value registered under it.
 *
 * Here: the registry table's definition ([table]: `partition_value` primary key, `partition_suffix`), the published
 * value → suffix map as a copy-on-write snapshot (weasel#583), and [partitions]. Not here (issue #6): reading and
 * writing the registry (`InitializeAsync`, `ResetValues`), and adding, widening, rebinding and dropping partitions
 * against a live database (`AddPartitionToAllTables`, `DropPartitionFromAllTables*`). [publishValues] is the
 * in-memory end of `InitializeAsync`.
 *
 * Every value and suffix in the registry is untrusted: a tenant id, read back from the database.
 */
class ManagedListPartitions(val identifier: String, tableName: DbObjectName) : ListPartitionManager {
    /** The registry table. */
    val table: Table = Table(tableName).apply {
        addColumn("partition_value", "varchar").asPrimaryKey().notNull()
        // null: the value lower-cased is the suffix
        addColumn("partition_suffix", "varchar")
    }

    /** The schema objects this feature owns. */
    fun schemaObjects(): List<SchemaObject> = listOf(table)

    // Never mutated once published: readers that captured a snapshot keep enumerating a complete map (weasel#583)
    @Volatile
    private var snapshot: Map<String, String> = emptyMap()
    private val lock = Any()

    /** The registered `value → suffix` pairs: an immutable snapshot. */
    val values: Map<String, String> get() = snapshot

    /**
     * Replace the registered pairs, as `InitializeAsync` does with the rows it read: a null suffix means the value
     * itself, and suffixes are lower-cased. Published in one assignment, so no reader sees it half-loaded.
     */
    fun publishValues(values: Map<String, String?>) {
        val map = LinkedHashMap<String, String>(values.size)
        for ((value, suffix) in values) map[value] = (suffix ?: value).lowercase()
        synchronized(lock) { snapshot = java.util.Collections.unmodifiableMap(map) }
    }

    /** Register more pairs (copy-on-write). */
    fun addValues(values: Map<String, String?>) {
        synchronized(lock) {
            val map = LinkedHashMap(snapshot)
            for ((value, suffix) in values) map[value] = (suffix ?: value).lowercase()
            snapshot = java.util.Collections.unmodifiableMap(map)
        }
    }

    /**
     * One partition per bucket, carrying every value registered under it. Grouped by the SANITIZED suffix: that is
     * the partition table's name, so it is the real bucket key (weasel#391's rule; Weasel grouped this path by the
     * raw suffix).
     */
    override fun partitions(): List<ListPartition> {
        val current = snapshot
        return current.entries.groupBy({ ListPartition.sanitizeSuffix(it.value) }, { PartitionValue.Text(it.key) })
            .map { (suffix, values) -> ListPartition(suffix, values) }
    }
}
