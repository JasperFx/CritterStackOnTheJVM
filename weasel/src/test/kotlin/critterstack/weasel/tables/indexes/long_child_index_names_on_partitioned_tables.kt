package critterstack.weasel.tables.indexes

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/partitioning/long_child_index_names_on_partitioned_tables.cs, every test: the name of each
 * partition's index in a concurrent partitioned build ([IndexDefinition.childIndexName]), and the build against a
 * real list-partitioned table, also over the leftovers of a failed run. Weasel applies through the migrator; here
 * through the DDL and [IndexSeam]. Schema `ip6_long_child_index_names`.
 */
class long_child_index_names_on_partitioned_tables {
    private val schema = "ip6_long_child_index_names"

    @BeforeEach
    fun createSchema() = Db.connect().use { IndexDb.recreateSchema(it, schema) }

    @AfterEach
    fun dropSchema() { Db.exec(IndexDb.dropSchemaSql(schema)) }

    private fun buildTable(withIndex: Boolean): Table {
        val table = Table(DbObjectName(schema, "care_docs"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
            .partitionByListValues()
            .addPartition("01058895", "01058895")
            .addPartition("01023456", "01023456")
        table.addColumn("body", "varchar")

        if (withIndex) {
            table.indexes.add(IndexDefinition(INDEX_NAME).againstColumns("body").also { it.isConcurrent = true })
        }
        return table
    }

    @Test
    fun every_child_index_name_fits_and_is_distinct() {
        val table = buildTable(withIndex = true)
        val index = table.indexes.single() as IndexDefinition

        val names = table.partitionTableNames().map { index.childIndexName(table, it) }

        assertTrue(names.all { it.length <= Identifier.MAX_BYTES }, names.toString())
        assertEquals(names.size, names.distinct().size)

        // The suffix stays readable, and the name is the same on every call: a rerun after a half-finished build has
        // to find the child it left behind
        assertTrue(names.any { it.endsWith("_01058895") })
        assertTrue(names.any { it.endsWith("_01023456") })
        assertEquals(names, table.partitionTableNames().map { index.childIndexName(table, it) })
    }

    @Test
    fun a_child_index_name_that_fits_is_unchanged() {
        val table = buildTable(withIndex = false)
        val index = IndexDefinition("idx_care_docs_body")

        assertEquals("idx_care_docs_body_01058895", index.childIndexName(table, "care_docs_01058895"))
    }

    @Test
    fun a_long_concurrent_index_can_be_added_to_an_existing_partitioned_table() {
        IndexSeam.applyTable(buildTable(withIndex = false))

        // Pre-fix both partitions' indexes truncated to the same name, so the second build failed
        val withIndex = buildTable(withIndex = true)
        IndexSeam.applyTable(withIndex)

        shouldBeFullyBuilt(withIndex)
    }

    @Test
    fun a_build_left_behind_under_the_truncated_name_is_finished_by_the_next_run() {
        IndexSeam.applyTable(buildTable(withIndex = false))

        val truncated = (INDEX_NAME + "_01058895").substring(0, Identifier.MAX_BYTES)
        Db.exec(
            "create index $INDEX_NAME on only ip6_long_child_index_names.care_docs (body); " + // sql-gate: fixed names of this test
                "create index $truncated on ip6_long_child_index_names.care_docs_01058895 (body); " + // sql-gate: fixed names of this test
                "alter index ip6_long_child_index_names.$INDEX_NAME attach partition ip6_long_child_index_names.$truncated", // sql-gate: fixed names of this test
        )

        val withIndex = buildTable(withIndex = true)
        IndexSeam.applyTable(withIndex)

        shouldBeFullyBuilt(withIndex)
    }

    private fun shouldBeFullyBuilt(withIndex: Table) {
        assertEquals(1L, Db.scalarLong(
            "select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid join pg_namespace n on n.oid = c.relnamespace " +
                "where n.nspname = ? and c.relname = ? and i.indisvalid", schema, INDEX_NAME,
        ), "not every partition's index was attached")

        assertEquals(withIndex.partitionTableNames().size.toLong(), Db.scalarLong(
            "select count(*) from pg_inherits h join pg_class parent on parent.oid = h.inhparent join pg_namespace n on n.oid = parent.relnamespace " +
                "where n.nspname = ? and parent.relname = ?", schema, INDEX_NAME,
        ))

        assertFalse(IndexSeam.changes(buildTable(withIndex = true)).hasChanges)
    }

    private companion object {
        // 61 characters: a valid name on its own, too long once a partition suffix is appended
        const val INDEX_NAME = "mt_doc_pre_go_live_care_34_idx_ngram_clientnamevolledigenaam"
    }
}
