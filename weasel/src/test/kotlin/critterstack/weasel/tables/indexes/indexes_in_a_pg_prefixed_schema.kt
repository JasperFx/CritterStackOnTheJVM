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
 * Weasel's Tables/indexes_in_a_pg_prefixed_schema.cs: indexes in a `pg`-prefixed schema (weasel#504: the introspection query's `NOT nspname LIKE 'pg%'` hid every index of such a schema; found in Wolverine#3997). The Weasel tests read the index back through
 * introspection, check the migration converges and apply it twice: issue #6. The creation half is ported: the DDL
 * names the schema correctly and creates the index, checked in `pg_indexes`. The schema keeps Weasel's name `pg3997`, the point of the test, and lives only in a rolled-back transaction, so it cannot collide with anything.
 */
class indexes_in_a_pg_prefixed_schema {
    private val schema = "pg3997"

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
        assertEquals("CREATE INDEX idx_docs_body ON pg3997.docs USING btree (body);", (table.indexes.single() as IndexDefinition).toDDL(table))

        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            Db.execOn(conn, table.toCreateSql())

            assertTrue(IndexDb.indexExists(conn, schema, "docs", "idx_docs_body"))
        }
    }
}
