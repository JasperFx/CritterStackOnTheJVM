package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.procedures.StoredProcedure
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.triggers.Trigger
import net.jasperfx.weasel.types.UserDefinedType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel.Postgresql.Tests `batched_introspection_queries`: [SchemaMigration.determine] runs every object's
 * introspection in one command, so each object has to read exactly its own result sets. One that reads too few or too
 * many is fine alone and breaks the moment anything follows it. Schema `m6_batched`.
 */
class batched_introspection_queries {
    private val schemaName = "m6_batched"

    @BeforeEach
    fun setUp() = M6.resetSchema(schemaName)

    @AfterEach
    fun tearDown() = M6.dropSchema(schemaName)

    private fun aTable() = table(schemaName, "thing", "id" to "integer")

    /** Weasel asserts only that a migration comes back; here also that the table after it was read as missing. */
    private fun determine(first: net.jasperfx.weasel.schema.SchemaObject): SchemaMigration {
        val thing = aTable()
        val migration = Db.connect().use { SchemaMigration.determine(it, first, thing) }
        assertEquals(2, migration.deltas.size)
        assertEquals(thing, migration.deltas[1].schemaObject)
        assertEquals(net.jasperfx.weasel.schema.SchemaPatchDifference.CREATE, migration.deltas[1].difference)
        return migration
    }

    @Test
    fun a_stored_procedure_followed_by_another_object() {
        val proc = StoredProcedure(
            DbObjectName(schemaName, "do_thing"),
            """
            create or replace procedure m6_batched.do_thing() language plpgsql as ${'$'}${'$'}
            begin
              perform 1;
            end;
            ${'$'}${'$'};
            """.trimIndent(),
        )

        determine(proc)
    }

    @Test
    fun a_user_defined_type_followed_by_another_object() {
        determine(UserDefinedType.enumType("m6_batched.mood", "happy", "sad"))
    }

    @Test
    fun a_trigger_followed_by_another_object() {
        val trigger = Trigger(
            DbObjectName(schemaName, "thing_stamp"),
            DbObjectName(schemaName, "thing"),
            // The function call only: Weasel passes the whole trigger clause, which its trigger never parses either
            "m6_batched.stamp()",
        )

        determine(trigger)
    }
}
