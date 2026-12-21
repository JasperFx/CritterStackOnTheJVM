package critterstack.weasel.tables.indexes

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/partitioning/long_child_index_names_on_partitioned_tables.cs, its two DDL tests: the name of each
 * partition's index in a concurrent partitioned build ([IndexDefinition.childIndexName]). The list partitioning is a
 * [StubPartitioning] naming the partitions as Weasel's list partitioning does (`{table}_{suffix}`); the two database
 * tests run the build through the migrator against leftovers of a failed run, issue #6.
 */
class long_child_index_names_on_partitioned_tables {
    private val schema = "idx_long_child_index_names"

    private fun buildTable(withIndex: Boolean): Table {
        val table = Table(DbObjectName(schema, "care_docs"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
        table.addColumn("body", "varchar")
        table.partitioning = StubPartitioning(listOf("tenant_id"), listOf("care_docs_01058895", "care_docs_01023456"))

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

    private companion object {
        // 61 characters: a valid name on its own, too long once a partition suffix is appended
        const val INDEX_NAME = "mt_doc_pre_go_live_care_34_idx_ngram_clientnamevolledigenaam"
    }
}
