package critterstack.weasel.tables.indexes

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/indexes_in_a_mixed_case_schema.cs: indexes in a mixed-case schema (the introspection query compared quoted renderings; weasel#750's sibling). The Weasel tests read the index back through
 * introspection, check the migration converges and apply it twice: issue #6. The creation half is ported: the DDL
 * names the schema correctly and creates the index, checked in `pg_indexes`. Schema `idx_MixedCaseSchema750` keeps the mixed case behind the `idx_` prefix.
 */
class indexes_in_a_mixed_case_schema {
    private val schema = "idx_MixedCaseSchema750"

    private fun buildTable(): Table {
        val table = Table(DbObjectName(schema, "docs"))
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("body", "text")
        table.indexes.add(IndexDefinition("idx_docs_body").againstColumns("body"))
        return table
    }

    /** Partial: created by the table's DDL and found in `pg_indexes`, not read back through introspection (issue #6). */
    @Test
    fun the_index_is_read_back_from_the_database() {
        val table = buildTable()
        assertEquals("CREATE INDEX idx_docs_body ON \"idx_MixedCaseSchema750\".docs USING btree (body);", (table.indexes.single() as IndexDefinition).toDDL(table))

        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            Db.execOn(conn, table.toCreateSql())

            assertTrue(IndexDb.indexExists(conn, schema, "docs", "idx_docs_body"))
        }
    }
}
