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
 * Weasel's Tables/mixed_case_table_with_index.cs (weasel#224): a mixed-case table with a unique index. Both Weasel
 * tests are about the second migration run (no delta, no `relation already exists`), which is issue #6; the
 * creation half is ported: the DDL quotes the table, and runs. Schema `idx_mixed_case` (Weasel: `mixed_case`), in a
 * rolled-back transaction.
 */
class mixed_case_table_with_index {
    private val schema = "idx_mixed_case"

    private fun buildTable(): Table {
        val table = Table(DbObjectName(schema, "TestRecords"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("fake_id", "uuid")
        table.addColumn("year", "integer")
        table.addColumn("month", "integer")
        table.indexes.add(IndexDefinition("ix_test_records_unique").againstColumns("fake_id", "year", "month").also { it.isUnique = true })
        return table
    }

    /** Partial: the first pass (creation). The delta check on the second pass is issue #6. */
    @Test
    fun should_detect_no_delta_after_creating_table_with_unique_index() {
        val table = buildTable()
        val index = table.indexes.single() as IndexDefinition
        assertEquals(
            "CREATE UNIQUE INDEX ix_test_records_unique ON idx_mixed_case.\"TestRecords\" USING btree (fake_id, year, month);",
            index.toDDL(table),
        )

        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            Db.execOn(conn, table.toCreateSql())

            assertTrue(IndexDb.indexExists(conn, schema, "TestRecords", "ix_test_records_unique"))
            assertEquals(1L, IndexDb.scalarLong(conn,
                "select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ? and i.indisunique",
                schema, "ix_test_records_unique"))
        }
    }
}
