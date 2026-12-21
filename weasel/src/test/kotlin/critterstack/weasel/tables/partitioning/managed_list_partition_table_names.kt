package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.indexes.IndexDb
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Weasel's managed_list_partition_table_names (weasel#520): partition table names resolve through the manager first.
 * Every test. The two concurrent-index tests build the table and the index from their DDL, each concurrent build
 * as a command of its own ([critterstack.weasel.tables.indexes.IndexDb.runScript], as Weasel's migrator splits
 * the script); adding the index to the existing table runs what the table delta writes for a missing index,
 * [IndexDefinition.buildCreateSql] with a concurrent build. Schema `ip6_managed_list_names` for those.
 */
class managed_list_partition_table_names {
    private val schemaName = "part_managed_names"

    private class StubPartitionManager(vararg values: String) : ListPartitionManager {
        private val partitions = values.map { ListPartition(it, it) }
        override fun partitions(): List<ListPartition> = partitions
    }

    private fun managedTable(withConcurrentIndex: Boolean = false, schema: String = schemaName): Table {
        val table = Table(DbObjectName(schema, "managed_docs"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
            .partitionByListValues()
            .usePartitionManager(StubPartitionManager("one", "two"))
        table.addColumn("body", "varchar")
        if (withConcurrentIndex) table.indexes.add(IndexDefinition("idx_managed_docs_body").againstColumns("body").also { it.isConcurrent = true })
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

    // ------------------------------------------------------------------ issue #6

    private val database = "ip6_managed_list_names"

    private fun parentIndexIsValid(): Boolean = Db.scalarLong(
        "select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid join pg_namespace n on n.oid = c.relnamespace " +
            "where n.nspname = ? and c.relname = 'idx_managed_docs_body' and i.indisvalid", database,
    ) == 1L

    private fun attachedChildIndexCount(): Long = Db.scalarLong(
        "select count(*) from pg_inherits h join pg_class parent on parent.oid = h.inhparent join pg_namespace n on n.oid = parent.relnamespace " +
            "where n.nspname = ? and parent.relname = 'idx_managed_docs_body'", database,
    )

    /** With an empty name list only step 1 rendered, and the parent index stayed invalid for ever (weasel#520). */
    @Test
    fun a_concurrent_index_on_a_manager_owned_table_becomes_valid() {
        PartitionTesting.resetSchema(database)
        try {
            IndexDb.runScript(managedTable(withConcurrentIndex = true, schema = database).toCreateSql(PostgresqlMigrator()))

            assertEquals(2L, attachedChildIndexCount(), "one attached index per manager partition")
            assertTrue(parentIndexIsValid(), "the parent index is still invalid")
        } finally {
            PartitionTesting.dropSchema(database)
        }
    }

    @Test
    fun a_concurrent_index_can_be_added_to_an_existing_manager_owned_table() {
        PartitionTesting.resetSchema(database)
        try {
            IndexDb.runScript(managedTable(withConcurrentIndex = false, schema = database).toCreateSql(PostgresqlMigrator()))
            Db.exec("insert into ip6_managed_list_names.managed_docs (id, tenant_id, body) values (gen_random_uuid(), 'one', 'x')")

            val withIndex = managedTable(withConcurrentIndex = true, schema = database)
            val index = withIndex.indexes.single() as IndexDefinition
            IndexDb.runScript(index.buildCreateSql(withIndex, true))

            assertEquals(2L, attachedChildIndexCount())
            assertTrue(parentIndexIsValid(), "the parent index is still invalid")
        } finally {
            PartitionTesting.dropSchema(database)
        }
    }

    /** `readOtherTables` strips a foreign key to a PARTITION of a partitioned table, keeping the one to its parent. */
    @Test
    fun a_foreign_key_to_a_manager_owned_partition_is_stripped() {
        val parent = managedTable()

        val child = Table(DbObjectName(schemaName, "child_docs"))
        child.addColumn("id", "uuid").asPrimaryKey()
        child.addColumn("doc_id", "uuid").foreignKeyTo(DbObjectName(schemaName, "managed_docs"), "id")
        child.addColumn("partition_doc_id", "uuid").foreignKeyTo(DbObjectName(schemaName, "managed_docs_one"), "id")

        assertEquals(2, child.foreignKeys.size, "the fixture did not add both foreign keys")

        child.readOtherTables(listOf(parent))

        assertEquals(listOf("managed_docs"), child.foreignKeys.map { it.linkedTable!!.name.value })
    }

    @Test
    fun a_foreign_key_to_an_unpartitioned_table_is_kept() {
        val plain = Table(DbObjectName(schemaName, "plain_docs"))
        plain.addColumn("id", "uuid").asPrimaryKey()

        val child = Table(DbObjectName(schemaName, "child_docs2"))
        child.addColumn("id", "uuid").asPrimaryKey()
        child.addColumn("doc_id", "uuid").foreignKeyTo(DbObjectName(schemaName, "plain_docs"), "id")

        child.readOtherTables(listOf(plain))

        assertEquals(1, child.foreignKeys.size)
    }
}
