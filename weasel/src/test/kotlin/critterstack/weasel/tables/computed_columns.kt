package critterstack.weasel.tables

import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas.assertNoDeltasAfterPatching
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.tables.Deltas.findDelta
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/computed_columns` (weasel#363), in the schema `t6_computed`: generated
 * columns are written, read back, and compared by their canonicalized expression. The first two tests are #5's DDL
 * checks, kept; they are not in Weasel's class.
 */
class computed_columns {
    companion object {
        const val SCHEMA = "t6_computed"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun baseTable(): Table = Table("$SCHEMA.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
    }

    private fun theTable(): Table = baseTable().apply { addColumn("full_name", "text").generatedAs("first_name || ' ' || last_name") }

    /** Not in Weasel's class (#5): the DDL. */
    @Test
    fun the_generated_column_is_written_as_stored() {
        assertTrue(theTable().toBasicCreateTableSql().contains("full_name text NULL GENERATED ALWAYS AS (first_name || ' ' || last_name) STORED"))
    }

    /** Not in Weasel's class (#5): the column is created and computed. */
    @Test
    fun the_generated_column_is_created_and_computed() {
        createInDatabase(theTable())

        assertEquals("s", TestSchemas.scalarText(
            "select attgenerated::text from pg_attribute where attrelid = 't6_computed.people'::regclass and attname = ?", "full_name"))
        Db.exec("insert into t6_computed.people (id, first_name, last_name) values (?, ?, ?)", 1, "Elton", "John")
        assertEquals("Elton John", TestSchemas.scalarText("select full_name from t6_computed.people where id = ?", 1))
    }

    @Test
    fun fetch_existing_reads_generation_expression() {
        val table = theTable()
        createInDatabase(table)

        val column = Deltas.fetchExisting(table)!!.columnFor("full_name")!!
        assertNotNull(column.computedExpression)
        assertEquals(CheckConstraint.canonicalize("first_name || ' ' || last_name"), CheckConstraint.canonicalize(column.computedExpression!!))
    }

    @Test
    fun computed_column_round_trips_with_no_delta() {
        val table = theTable()
        createInDatabase(table)
        assertEquals(SchemaPatchDifference.NONE, findDelta(table).difference)
    }

    @Test
    fun changed_expression_is_detected_and_migrated() {
        createInDatabase(theTable())

        val changed = baseTable().apply { addColumn("full_name", "text").generatedAs("last_name || ', ' || first_name") }
        assertEquals(SchemaPatchDifference.UPDATE, findDelta(changed).difference)

        assertNoDeltasAfterPatching(changed)
    }

    @Test
    fun adding_a_computed_column_to_an_existing_table() {
        createInDatabase(baseTable())

        val expanded = theTable()
        assertEquals(SchemaPatchDifference.UPDATE, findDelta(expanded).difference)

        assertNoDeltasAfterPatching(expanded)
    }

    @Test
    fun not_null_computed_column_can_still_be_added() {
        createInDatabase(baseTable())

        val expanded = baseTable().apply { addColumn("full_name", "text").generatedAs("first_name || ' ' || last_name").notNull() }
        assertEquals(SchemaPatchDifference.UPDATE, findDelta(expanded).difference)

        assertNoDeltasAfterPatching(expanded)
    }

    @Test
    fun undeclared_generated_columns_are_left_alone() {
        createInDatabase(theTable())

        // The model doesn't know full_name is generated: the actual column is left untouched
        val unaware = baseTable().apply { addColumn("full_name", "text") }
        assertEquals(SchemaPatchDifference.NONE, findDelta(unaware).difference)
    }
}
