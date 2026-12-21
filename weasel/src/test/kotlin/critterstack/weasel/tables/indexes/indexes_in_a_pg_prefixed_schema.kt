package critterstack.weasel.tables.indexes

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/indexes_in_a_pg_prefixed_schema.cs: indexes in a `pg`-prefixed schema (weasel#504: the introspection query's `NOT nspname LIKE 'pg%'` hid every index of such a schema; found in Wolverine#3997). The Weasel tests read the index back through
 * introspection, check the migration converges and apply it twice. Here (issue #6) the index half goes through
 * [IndexSeam], the read-back and comparison the table delta calls; the primary-key tests need the table delta itself. The schema keeps Weasel's name `pg3997`, the point of the test, and lives only in a rolled-back transaction, so it cannot collide with anything.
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

    /** Created by the table's DDL, found in `pg_indexes`, and read back from `pg_get_indexdef` through [IndexSeam]. */
    @Test
    fun the_index_is_read_back_from_the_database() {
        val table = buildTable()
        assertEquals("CREATE INDEX idx_docs_body ON pg3997.docs USING btree (body);", (table.indexes.single() as IndexDefinition).toDDL(table))

        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            Db.execOn(conn, table.toCreateSql())

            assertTrue(IndexDb.indexExists(conn, schema, "docs", "idx_docs_body"))
            assertTrue(IndexSeam.existingIndexes(buildTable(), conn).any { it.name.value == "idx_docs_body" })
        }
    }

    // ------------------------------------------------------------------ issue #6

    /**
     * The index half of the migration through [IndexSeam]: applied, the index reads back (from `pg_get_indexdef`,
     * schema qualified as PostgreSQL quotes it) as the declared one. In a rolled-back transaction.
     */
    @Test
    fun the_migration_converges() {
        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            IndexSeam.applyTable(buildTable(), conn)

            assertEquals(listOf("idx_docs_body"), IndexSeam.existingIndexes(buildTable(), conn).map { it.name.value })
            val changes = IndexSeam.changes(buildTable(), conn)
            assertFalse(changes.hasChanges, changes.toString())
        }
    }

    /** The second apply re-issued `create index` and failed with 42P07 when the index was not read back. */
    @Test
    fun applying_twice_does_not_throw() {
        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            IndexSeam.applyTable(buildTable(), conn)
            IndexSeam.applyTable(buildTable(), conn)
        }
    }
}
