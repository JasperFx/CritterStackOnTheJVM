package critterstack.weasel.functions

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.schema.toDropSql
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.TestSchemas
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Functions/FunctionTests`, in the schema `tbl_functions` (Weasel's `functions`).
 * Fetching the existing function, its delta, applying and rolling back are issue #6.
 */
class FunctionTests {
    companion object {
        const val SCHEMA = "tbl_functions_fn"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    private val theFunctionBody = """
CREATE OR REPLACE FUNCTION tbl_functions_fn.mt_get_next_hi(entity varchar) RETURNS integer AS
$$
DECLARE
    current_value bigint;
    next_value bigint;
BEGIN
    select hi_value into current_value from tbl_functions_fn.mt_hilo where entity_name = entity;
    IF current_value is null THEN
        insert into tbl_functions_fn.mt_hilo (entity_name, hi_value) values (entity, 0);
        next_value := 0;
    ELSE
        next_value := current_value + 1;
        update tbl_functions_fn.mt_hilo set hi_value = next_value where entity_name = entity and hi_value = current_value;

        IF NOT FOUND THEN
            next_value := -1;
        END IF;
    END IF;

    return next_value;
END

$$ LANGUAGE plpgsql;
"""

    private val theHiloTable = Table("$SCHEMA.mt_hilo").apply {
        addColumn("entity_name", "varchar").asPrimaryKey()
        addColumn("next_value", "integer")
        addColumn("hi_value", "integer")
    }

    @Test
    fun for_removal() {
        val function = Function.forRemoval("functions.mt_hilo")
        assertTrue(function.isRemoved)
        assertEquals("functions.mt_hilo", function.identifier.qualifiedName)
        assertTrue(function.dropStatements().isEmpty())
    }

    @Test
    fun can_read_the_function_identifier_from_a_function_body() {
        assertEquals(DbObjectName(SCHEMA, "mt_get_next_hi"), Function.parseIdentifier(theFunctionBody))
    }

    @Test
    fun can_derive_the_drop_statement_from_the_body() {
        val function = Function(DbObjectName(SCHEMA, "mt_get_next_hi"), theFunctionBody)
        assertEquals("drop function if exists tbl_functions_fn.mt_get_next_hi(varchar);", function.dropStatements().single())
    }

    @Test
    fun can_build_function_object_from_body() {
        val function = Function.forSql(theFunctionBody)
        assertEquals(DbObjectName(SCHEMA, "mt_get_next_hi"), function.identifier)
        assertEquals("drop function if exists tbl_functions_fn.mt_get_next_hi(varchar);", function.dropStatements().single())
    }

    @Test
    fun can_build_function_in_database() {
        TestSchemas.reset(SCHEMA)
        TestSchemas.create(theHiloTable)

        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        assertEquals(0L, Db.scalarLong("select tbl_functions_fn.mt_get_next_hi(?)", "foo"))
        assertTrue(TestSchemas.functionExists(SCHEMA, "mt_get_next_hi"))
    }

    /** Not in Weasel's class: the create statement is the body, the drop its derived statement, each on a line. */
    @Test
    fun create_and_drop_statements() {
        val function = Function.forSql(theFunctionBody)
        assertEquals(theFunctionBody + "\n", function.toCreateSql())
        assertEquals(theFunctionBody + "\n", function.body())
        assertEquals("drop function if exists tbl_functions_fn.mt_get_next_hi(varchar);\n", function.toDropSql())

        val given = Function(DbObjectName(SCHEMA, "f"), "select 1;", listOf("drop function a();", "drop function b();"))
        assertEquals("drop function a();\ndrop function b();\n", given.toDropSql())
    }

    @Test
    fun create_then_drop_in_the_database() {
        TestSchemas.reset(SCHEMA)
        TestSchemas.create(theHiloTable)
        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        TestSchemas.dropObject(function)
        assertFalse(TestSchemas.functionExists(SCHEMA, "mt_get_next_hi"))
    }

    /** Not in Weasel's class: a name delimited in the body is held bare, as the catalog reports it. */
    @Test
    fun a_delimited_name_in_the_body_is_unquoted() {
        val function = Function.forSql("CREATE OR REPLACE FUNCTION \"My Schema\".\"Next\"(entity varchar) RETURNS integer AS \$\$ select 1 \$\$ LANGUAGE sql;")
        assertEquals(DbObjectName("My Schema", "Next"), function.identifier)
        assertEquals("\"My Schema\".\"Next\"", function.identifier.sql)
    }

    @Test
    fun a_signature_without_arguments() {
        assertEquals("public.f()", Function.parseSignature("create function public.f() returns int as \$\$ select 1 \$\$ language sql;"))
    }
}
