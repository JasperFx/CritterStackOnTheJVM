package critterstack.weasel.triggers

import critterstack.weasel.DbObjectName
import critterstack.weasel.applyChanges
import critterstack.weasel.dropSchema
import critterstack.weasel.functions.Function
import critterstack.weasel.resetSchema
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.findDelta
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.TestSchemas
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.util.EnumSet

/**
 * Port of Weasel.Postgresql.Tests `Triggers/TriggerTests` (weasel#452), in the schema `o6_triggers`. The table is
 * created with its own DDL (its delta is the tables port's); the function and the trigger through `applyChanges`.
 */
class TriggerTests {
    companion object {
        const val SCHEMA = "o6_triggers"

        @JvmStatic @AfterAll fun drop() = Db.connect().use { it.dropSchema(SCHEMA) }

        private fun sourceTable() = Table("o6_triggers.orders").apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("note", "varchar")
        }

        private fun auditFunction() = Function(
            DbObjectName(SCHEMA, "stamp_note"),
            """CREATE OR REPLACE FUNCTION o6_triggers.stamp_note() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.note := 'touched';
    RETURN NEW;
END;
$$;""",
        )

        private fun newTrigger() = Trigger("o6_triggers.stamp_note_trigger", "o6_triggers.orders", "o6_triggers.stamp_note()").apply {
            timing = TriggerTiming.BEFORE
            events = EnumSet.of(TriggerEvent.INSERT)
        }
    }

    @BeforeEach fun reset() = Db.connect().use { it.resetSchema(SCHEMA) }

    private fun setUp(c: Connection) {
        TestSchemas.create(sourceTable())
        auditFunction().applyChanges(c)
    }

    @Test
    fun the_create_statement_executes_a_function_rather_than_a_body() {
        val sql = newTrigger().createStatement()
        assertTrue(sql.contains("EXECUTE FUNCTION o6_triggers.stamp_note()"), sql)
        assertTrue(sql.contains("BEFORE INSERT"), sql)
        assertTrue(sql.contains("FOR EACH ROW"), sql)
    }

    @Test
    fun several_events_render_as_an_or_list_in_a_stable_order() {
        val trigger = newTrigger()
        trigger.events = EnumSet.of(TriggerEvent.DELETE, TriggerEvent.INSERT)
        assertTrue(trigger.createStatement().contains("INSERT OR DELETE"))
    }

    @Test
    fun a_trigger_round_trips_and_reports_no_delta() {
        Db.connect().use { c ->
            setUp(c)
            val trigger = newTrigger()
            trigger.applyChanges(c)
            assertTrue(trigger.existsInDatabase(c))
            assertEquals(SchemaPatchDifference.NONE, trigger.findDelta(c).difference)
        }
    }

    @Test
    fun the_trigger_actually_fires() {
        Db.connect().use { c ->
            setUp(c)
            newTrigger().applyChanges(c)
            Db.exec("insert into o6_triggers.orders (id) values (1)")
            assertEquals("touched", TestSchemas.scalarText("select note from o6_triggers.orders where id = ?", 1))
        }
    }

    @Test
    fun a_changed_trigger_reports_update_and_applying_it_converges() {
        Db.connect().use { c ->
            setUp(c)
            newTrigger().applyChanges(c)

            val changed = newTrigger()
            changed.events = EnumSet.of(TriggerEvent.INSERT, TriggerEvent.UPDATE)
            assertEquals(SchemaPatchDifference.UPDATE, changed.findDelta(c).difference)

            changed.applyChanges(c)
            assertEquals(SchemaPatchDifference.NONE, changed.findDelta(c).difference)
        }
    }

    @Test
    fun dropping_the_schema_takes_its_triggers_with_it() {
        Db.connect().use { c ->
            setUp(c)
            newTrigger().applyChanges(c)
            c.resetSchema(SCHEMA)
            assertFalse(newTrigger().existsInDatabase(c))
        }
    }

    /** Not in Weasel's class: the whole DDL, a statement-level trigger with a condition, and keyword names. */
    @Test
    fun the_ddl_drops_first_and_quotes_names() {
        val trigger = Trigger(DbObjectName("Audit", "order"), DbObjectName("Audit", "Orders"), "audit.stamp();")
        trigger.timing = TriggerTiming.AFTER
        trigger.events = EnumSet.of(TriggerEvent.TRUNCATE, TriggerEvent.UPDATE)
        trigger.forEachRow = false
        trigger.condition = "pg_trigger_depth() < 1"
        assertEquals(
            "DROP TRIGGER IF EXISTS \"order\" ON \"Audit\".\"Orders\";\n" +
                "CREATE TRIGGER \"order\" AFTER UPDATE OR TRUNCATE ON \"Audit\".\"Orders\" FOR EACH STATEMENT WHEN (pg_trigger_depth() < 1) EXECUTE FUNCTION audit.stamp();\n",
            trigger.toCreateSql(),
        )
    }

    /** Not in Weasel's class: a trigger with no events is refused, as Weasel's `EventList` does. */
    @Test
    fun a_trigger_with_no_events_is_refused() {
        val trigger = newTrigger()
        trigger.events = emptySet()
        assertThrows(IllegalStateException::class.java) { trigger.createStatement() }
    }
}
