package net.jasperfx.weasel.tables.indexes

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/partitioning/concurrent_indexes_on_partitioned_tables.cs (weasel#494), every test: a concurrent
 * index on a list-partitioned table is built in three steps (`ON ONLY` parent, a concurrent build per partition,
 * `ATTACH`), its parent becomes valid, it reads back as the declared index, and a changed one is rebuilt. Weasel
 * applies through `SchemaMigration` + the migrator; here through the table's DDL and [IndexSeam] (the index half of
 * the delta), each concurrent build a command of its own. Schema `ip6_concurrent_partition_indexes`.
 */
class concurrent_indexes_on_partitioned_tables {
    private val schema = "ip6_concurrent_partition_indexes"

    @BeforeEach
    fun createSchema() = Db.connect().use { IndexDb.recreateSchema(it, schema) }

    @AfterEach
    fun dropSchema() { Db.exec(IndexDb.dropSchemaSql(schema)) }

    private fun buildTable(withConcurrentIndex: Boolean): Table {
        val table = Table(DbObjectName(schema, "partitioned_docs"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
            .partitionByListValues()
            .addPartition("one", "one")
            .addPartition("two", "two")
        table.addColumn("body", "varchar")
        if (withConcurrentIndex) table.indexes.add(IndexDefinition("idx_partitioned_docs_body").againstColumns("body").also { it.isConcurrent = true })
        return table
    }

    private fun parentIndexIsValid(): Boolean = Db.scalarLong(
        "select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid join pg_namespace n on n.oid = c.relnamespace " +
            "where n.nspname = ? and c.relname = 'idx_partitioned_docs_body' and i.indisvalid", schema,
    ) == 1L

    private fun attachedChildIndexCount(): Long = Db.scalarLong(
        "select count(*) from pg_inherits h join pg_class parent on parent.oid = h.inhparent join pg_namespace n on n.oid = parent.relnamespace " +
            "where n.nspname = ? and parent.relname = 'idx_partitioned_docs_body'", schema,
    )

    @Test
    fun a_concurrent_index_can_be_created_on_a_partitioned_table() {
        val table = buildTable(withConcurrentIndex = true)

        // Pre-fix: 0A000, cannot create index on partitioned table concurrently
        IndexSeam.applyTable(table)

        // Every partition, the default one included: an index that skipped it would leave the parent invalid
        val expected = table.partitioning!!.partitionTableNames(table).size
        assertEquals(3, expected, "two named partitions plus the default")

        assertEquals(expected.toLong(), attachedChildIndexCount(), "one attached index per partition")
        assertTrue(parentIndexIsValid(), "the parent index is still invalid")
    }

    @Test
    fun a_concurrent_index_can_be_added_to_an_existing_partitioned_table() {
        IndexSeam.applyTable(buildTable(withConcurrentIndex = false))
        Db.exec("insert into ip6_concurrent_partition_indexes.partitioned_docs (id, tenant_id, body) values (gen_random_uuid(), 'one', 'x')")

        val withIndex = buildTable(withConcurrentIndex = true)
        assertEquals(listOf("idx_partitioned_docs_body"), IndexSeam.changes(withIndex).missing.map { it.name.value })

        IndexSeam.applyTable(withIndex)

        assertEquals(withIndex.partitioning!!.partitionTableNames(withIndex).size.toLong(), attachedChildIndexCount())
        assertTrue(parentIndexIsValid())
    }

    /** `pg_get_indexdef` renders the parent `ON ONLY` (weasel#869); it still reads back as the declared index. */
    @Test
    fun the_migration_converges() {
        IndexSeam.applyTable(buildTable(withConcurrentIndex = true))

        val changes = IndexSeam.changes(buildTable(withConcurrentIndex = true))
        assertFalse(changes.hasChanges, changes.toString())
    }

    @Test
    fun a_changed_concurrent_index_is_rebuilt() {
        IndexSeam.applyTable(buildTable(withConcurrentIndex = true))

        // Same name, other columns: a rebuild rather than an addition
        val changed = buildTable(withConcurrentIndex = false)
        changed.indexes.add(IndexDefinition("idx_partitioned_docs_body").againstColumns("body", "tenant_id").also { it.isConcurrent = true })

        assertEquals(listOf("idx_partitioned_docs_body"), IndexSeam.changes(changed).different.map { it.first.name.value })

        IndexSeam.applyTable(changed)

        assertEquals(changed.partitioning!!.partitionTableNames(changed).size.toLong(), attachedChildIndexCount())
        assertTrue(parentIndexIsValid())
        assertFalse(IndexSeam.changes(changed).hasChanges)
    }

    @Test
    fun an_unpartitioned_table_still_gets_a_plain_concurrent_index() {
        val table = Table(DbObjectName(schema, "plain"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("body", "varchar")
        table.indexes.add(IndexDefinition("idx_plain_body").againstColumns("body").also { it.isConcurrent = true })

        val ddl = table.toCreateSql()
        assertTrue(ddl.contains("CONCURRENTLY"), ddl)
        assertFalse(ddl.contains("ATTACH PARTITION"), ddl)

        IndexSeam.applyTable(table)

        assertFalse(IndexSeam.changes(table).hasChanges)
    }
}
