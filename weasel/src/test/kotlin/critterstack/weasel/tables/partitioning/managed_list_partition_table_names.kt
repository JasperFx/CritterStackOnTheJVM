package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Weasel's managed_list_partition_table_names (weasel#520): partition table names resolve through the manager first.
 *
 * Not ported (issue #6, migrations and introspection): a_concurrent_index_on_a_manager_owned_table_becomes_valid,
 * a_concurrent_index_can_be_added_to_an_existing_manager_owned_table, a_foreign_key_to_a_manager_owned_partition_is_stripped,
 * a_foreign_key_to_an_unpartitioned_table_is_kept (`ReadOtherTables`).
 */
class managed_list_partition_table_names {
    private val schemaName = "part_managed_names"

    private class StubPartitionManager(vararg values: String) : ListPartitionManager {
        private val partitions = values.map { ListPartition(it, it) }
        override fun partitions(): List<ListPartition> = partitions
    }

    private fun managedTable(): Table {
        val table = Table(DbObjectName(schemaName, "managed_docs"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
            .partitionByListValues()
            .usePartitionManager(StubPartitionManager("one", "two"))
        table.addColumn("body", "varchar")
        return table
    }

    @Test
    fun the_manager_supplies_the_partition_table_names() {
        val table = managedTable()
        assertEquals(listOf("managed_docs_one", "managed_docs_two"), table.partitioning!!.partitionTableNames(table))
    }

    @Test
    fun a_manager_owned_partitioning_does_not_enumerate_nothing() {
        val table = managedTable()
        assertFalse(table.partitioning!!.partitionTableNames(table).isEmpty())
    }

    @Test
    fun a_statically_declared_partitioning_is_unaffected() {
        val table = Table(DbObjectName(schemaName, "static_docs"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
            .partitionByListValues()
            .addPartition("one", "one")
            .addPartition("two", "two")

        assertEquals(listOf("static_docs_one", "static_docs_two", "static_docs_default"), table.partitioning!!.partitionTableNames(table))
    }
}
