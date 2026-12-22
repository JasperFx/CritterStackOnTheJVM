package net.jasperfx.weasel.functions

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.tables.TestSchemas
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

/** Port of Weasel.Postgresql.Tests `Functions/UpsertFunctionTests`, in the schema `tbl_functions_upsert`. */
class UpsertFunctionTests {
    companion object {
        const val SCHEMA = "tbl_functions_upsert"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    private val theHiloTable = Table("$SCHEMA.mt_hilo").apply {
        addColumn("entity_name", "varchar(200)").asPrimaryKey()
        addColumn("next_value", "integer")
        addColumn("hi_value", "integer")
    }

    private val theFunction = UpsertFunction(DbObjectName(SCHEMA, "upsert_mt_hilo"), theHiloTable, "next_value", "hi_value")

    @BeforeEach
    fun initialize() {
        TestSchemas.reset(SCHEMA)
        TestSchemas.create(theHiloTable)
    }

    @Test
    fun can_create_the_function() {
        TestSchemas.create(theFunction)
        assertTrue(TestSchemas.functionExists(SCHEMA, "upsert_mt_hilo"))
    }

    /** Not in Weasel's class: Weasel's layout, and the drop derived from it. */
    @Test
    fun the_generated_function_is_weasels() {
        assertEquals(
            "\n" +
                "CREATE OR REPLACE FUNCTION tbl_functions_upsert.upsert_mt_hilo(p_entity_name text, p_next_value integer, p_hi_value integer) RETURNS void LANGUAGE plpgsql\n" +
                "AS \$function\$\n" +
                "DECLARE\n" +
                "  final_version uuid;\n" +
                "BEGIN\n" +
                "INSERT INTO tbl_functions_upsert.mt_hilo (entity_name, next_value, hi_value) VALUES (p_entity_name, p_next_value, p_hi_value)\n" +
                "  ON CONFLICT ON CONSTRAINT pkey_mt_hilo_entity_name\n" +
                "  DO UPDATE SET next_value = p_next_value, hi_value = p_hi_value;\n" +
                "END;\n" +
                "\$function\$;\n" +
                "\n",
            theFunction.toCreateSql(),
        )
        assertEquals("drop function if exists tbl_functions_upsert.upsert_mt_hilo(text, integer, integer);", theFunction.dropStatements().single())
    }

    @Test
    fun can_execute_the_function() {
        TestSchemas.create(theFunction)

        val entityName = UUID.randomUUID().toString()
        call(entityName, 5, 10)
        assertEquals(5 to 10, readEntity(entityName))

        call(entityName, 15, 25)
        call(UUID.randomUUID().toString(), 16, 26)

        assertEquals(15 to 25, readEntity(entityName))
    }

    private fun call(entityName: String, next: Int, high: Int) =
        Db.exec("select tbl_functions_upsert.upsert_mt_hilo(?, ?, ?)", entityName, next, high)

    private fun readEntity(entityName: String): Pair<Int, Int> = Db.connect().use { c ->
        c.prepareStatement("select next_value, hi_value from tbl_functions_upsert.mt_hilo where entity_name = ?").use { ps ->
            ps.setString(1, entityName)
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) to rs.getInt(2) }
        }
    }
}
