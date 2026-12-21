package critterstack.weasel.procedures

import critterstack.weasel.applyChanges
import critterstack.weasel.dropSchema
import critterstack.weasel.resetSchema
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.findDelta
import critterstack.weasel.tables.TestSchemas
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection

/** Port of Weasel.Postgresql.Tests `Procedures/StoredProcedureTests` (weasel#451), in the schema `o6_procedures`. */
class StoredProcedureTests {
    companion object {
        const val SCHEMA = "o6_procedures"

        @JvmStatic @AfterAll fun drop() = Db.connect().use { it.dropSchema(SCHEMA) }

        private const val STAMP = """CREATE OR REPLACE PROCEDURE o6_procedures.stamp(n int) LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO o6_procedures.log (note) VALUES ('touched');
END;
$$;"""

        /** Weasel interpolates the note; here the one changed body swaps the constant's word. */
        private fun newProcedure(note: String = "touched") = StoredProcedure("o6_procedures.stamp", STAMP.replace("touched", note))
    }

    @BeforeEach fun reset() = Db.connect().use { it.resetSchema(SCHEMA) }

    private fun createLogTable() = Db.exec("create table o6_procedures.log (id serial primary key, note varchar(100))")

    @Test
    fun the_body_is_taken_from_between_the_dollar_quotes() {
        assertEquals("BEGIN NULL; END;", StoredProcedure.extractBody("CREATE PROCEDURE x() AS $$ BEGIN NULL; END; $$;").trim())
    }

    @Test
    fun a_tagged_dollar_quote_is_handled_too() {
        assertEquals("BEGIN NULL; END;", StoredProcedure.extractBody("CREATE PROCEDURE x() AS \$body\$ BEGIN NULL; END; \$body\$;").trim())
    }

    @Test
    fun a_procedure_round_trips_and_reports_no_delta() {
        Db.connect().use { c ->
            createLogTable()
            val procedure = newProcedure()
            procedure.applyChanges(c)
            assertTrue(procedure.existsInDatabase(c))
            assertEquals(SchemaPatchDifference.NONE, procedure.findDelta(c).difference)
        }
    }

    @Test
    fun an_unchanged_procedure_does_not_report_permanent_drift() {
        Db.connect().use { c ->
            createLogTable()
            newProcedure().applyChanges(c)
            assertEquals(SchemaPatchDifference.NONE, newProcedure().findDelta(c).difference)
            assertEquals(SchemaPatchDifference.NONE, newProcedure().findDelta(c).difference)
        }
    }

    @Test
    fun the_procedure_actually_runs() {
        Db.connect().use { c ->
            createLogTable()
            newProcedure().applyChanges(c)
            Db.exec("call o6_procedures.stamp(1)")
            assertEquals("touched", TestSchemas.scalarText("select note from o6_procedures.log limit 1"))
        }
    }

    @Test
    fun a_changed_body_reports_update_and_applying_it_converges() {
        Db.connect().use { c ->
            createLogTable()
            newProcedure().applyChanges(c)
            val changed = newProcedure("changed")
            assertEquals(SchemaPatchDifference.UPDATE, changed.findDelta(c).difference)
            changed.applyChanges(c)
            assertEquals(SchemaPatchDifference.NONE, changed.findDelta(c).difference)
        }
    }

    @Test
    fun dropping_the_schema_takes_its_procedures_with_it() {
        Db.connect().use { c ->
            createLogTable()
            newProcedure().applyChanges(c)
            c.resetSchema(SCHEMA)
            assertFalse(newProcedure().existsInDatabase(c))
        }
    }

    /** Not in Weasel's class: a procedure marked removed is dropped by its delta, and then reports nothing to do. */
    @Test
    fun a_removed_procedure_is_dropped() {
        Db.connect().use { c: Connection ->
            createLogTable()
            newProcedure().applyChanges(c)
            val removed = newProcedure().also { it.isRemoved = true }
            assertEquals(SchemaPatchDifference.UPDATE, removed.findDelta(c).difference)
            removed.applyChanges(c)
            assertFalse(removed.existsInDatabase(c))
            assertEquals(SchemaPatchDifference.NONE, removed.findDelta(c).difference)
        }
    }
}
