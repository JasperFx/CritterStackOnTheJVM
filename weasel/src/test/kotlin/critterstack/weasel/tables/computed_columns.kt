package critterstack.weasel.tables

import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/computed_columns` (weasel#363), the DDL half: every test in Weasel's class
 * reads the column back with FetchExisting or diffs it, which is issue #6. Here the generated column's DDL is
 * created and checked in the catalog, in the schema `tbl_computed`.
 */
class computed_columns {
    companion object {
        const val SCHEMA = "tbl_computed"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun theTable(): Table = Table("$SCHEMA.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
        addColumn("full_name", "text").generatedAs("first_name || ' ' || last_name")
    }

    @Test
    fun the_generated_column_is_written_as_stored() {
        assertTrue(theTable().toBasicCreateTableSql().contains("full_name text NULL GENERATED ALWAYS AS (first_name || ' ' || last_name) STORED"))
    }

    @Test
    fun the_generated_column_is_created_and_computed() {
        TestSchemas.create(theTable())

        assertEquals("s", TestSchemas.scalarText(
            "select attgenerated::text from pg_attribute where attrelid = 'tbl_computed.people'::regclass and attname = ?", "full_name"))

        Db.exec("insert into tbl_computed.people (id, first_name, last_name) values (?, ?, ?)", 1, "Elton", "John")
        assertEquals("Elton John", TestSchemas.scalarText("select full_name from tbl_computed.people where id = ?", 1))
    }

    @Test
    fun not_null_computed_column_can_still_be_added() {
        val expanded = theTable()
        expanded.modifyColumn("full_name").notNull()
        assertTrue(expanded.columnFor("full_name")!!.canAdd())

        TestSchemas.create(expanded)
        assertTrue(TestSchemas.tableExists(SCHEMA, "people"))
    }
}
