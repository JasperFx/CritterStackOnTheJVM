package critterstack.weasel.functions

import critterstack.weasel.DbObjectName
import critterstack.weasel.applyChanges
import critterstack.weasel.existingFunctions
import critterstack.weasel.findExistingFunction
import critterstack.weasel.functionExists
import critterstack.weasel.rollbackAll
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.schema.toDropSql
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.TestSchemas
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Functions/FunctionTests`, in the schema `o6_functions` (Weasel's `functions`).
 * All 17 of Weasel's tests: the DDL half came with #5, fetching the existing function, its delta, applying and
 * rolling back with #6. Weasel's `CreateSchemaObjectInDatabase` executes the object's create DDL here.
 */
class FunctionTests {
    companion object {
        const val SCHEMA = "o6_functions"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    private val theFunctionBody = """
CREATE OR REPLACE FUNCTION o6_functions.mt_get_next_hi(entity varchar) RETURNS integer AS
$$
DECLARE
    current_value bigint;
    next_value bigint;
BEGIN
    select hi_value into current_value from o6_functions.mt_hilo where entity_name = entity;
    IF current_value is null THEN
        insert into o6_functions.mt_hilo (entity_name, hi_value) values (entity, 0);
        next_value := 0;
    ELSE
        next_value := current_value + 1;
        update o6_functions.mt_hilo set hi_value = next_value where entity_name = entity and hi_value = current_value;

        IF NOT FOUND THEN
            next_value := -1;
        END IF;
    END IF;

    return next_value;
END

$$ LANGUAGE plpgsql;
"""

    private val theDifferentBody = """
CREATE OR REPLACE FUNCTION o6_functions.mt_get_next_hi(entity varchar) RETURNS integer AS
$$
DECLARE
    current_value bigint;
    next_value bigint;
BEGIN
    update o6_functions.mt_hilo set hi_value = next_value where entity_name = entity and hi_value = current_value;

    return 1;
END

$$ LANGUAGE plpgsql;
"""

    private val theEvenDifferentBody = """
CREATE OR REPLACE FUNCTION o6_functions.mt_get_next_hi(entity varchar, name varchar) RETURNS integer AS
$$
DECLARE
    current_value bigint;
    next_value bigint;
BEGIN
    update o6_functions.mt_hilo set hi_value = next_value where entity_name = entity and hi_value = current_value;

    return 1;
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
        assertEquals("drop function if exists o6_functions.mt_get_next_hi(varchar);", function.dropStatements().single())
    }

    @Test
    fun can_build_function_object_from_body() {
        val function = Function.forSql(theFunctionBody)
        assertEquals(DbObjectName(SCHEMA, "mt_get_next_hi"), function.identifier)
        assertEquals("drop function if exists o6_functions.mt_get_next_hi(varchar);", function.dropStatements().single())
    }

    @Test
    fun can_build_function_in_database() {
        TestSchemas.reset(SCHEMA)
        TestSchemas.create(theHiloTable)

        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        assertEquals(0L, Db.scalarLong("select o6_functions.mt_get_next_hi(?)", "foo"))
        assertTrue(TestSchemas.functionExists(SCHEMA, "mt_get_next_hi"))
    }

    /** Not in Weasel's class: the create statement is the body, the drop its derived statement, each on a line. */
    @Test
    fun create_and_drop_statements() {
        val function = Function.forSql(theFunctionBody)
        assertEquals(theFunctionBody + "\n", function.toCreateSql())
        assertEquals(theFunctionBody + "\n", function.body())
        assertEquals("drop function if exists o6_functions.mt_get_next_hi(varchar);\n", function.toDropSql())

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

    private fun resetWithHiloTable() {
        TestSchemas.reset(SCHEMA)
        TestSchemas.create(theHiloTable)
    }

    private fun assertNoDeltasAfterPatching(function: Function) = Db.connect().use { c ->
        function.applyChanges(c)
        assertEquals(SchemaPatchDifference.NONE, function.findDelta(c).difference)
    }

    @Test
    fun existing_functions_extension_method() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        Db.connect().use { c ->
            assertTrue(c.existingFunctions().contains(function.identifier))
            assertEquals(listOf(function.identifier), c.existingFunctions("mt_get%", listOf(SCHEMA)))
            assertNotNull(c.findExistingFunction(function.identifier))
        }
    }

    @Test
    fun can_fetch_the_existing() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        val existing = Db.connect().use { function.fetchExisting(it) }!!
        assertEquals(DbObjectName(SCHEMA, "mt_get_next_hi"), existing.identifier)
        assertEquals("DROP FUNCTION IF EXISTS o6_functions.mt_get_next_hi(entity character varying);", existing.dropStatements().single())
        assertNotNull(existing.body())
    }

    @Test
    fun can_fetch_the_delta_when_the_existing_does_not_exist() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        Db.connect().use { c ->
            assertNull(function.fetchExisting(c))
            assertEquals(SchemaPatchDifference.CREATE, function.findDelta(c).difference)
        }
    }

    @Test
    fun for_removal_mechanics() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        val toRemove = Function.forRemoval(function.identifier)
        Db.connect().use { c -> assertEquals(SchemaPatchDifference.UPDATE, toRemove.findDelta(c).difference) }

        assertNoDeltasAfterPatching(toRemove)
        Db.connect().use { c -> assertFalse(c.functionExists(toRemove.identifier)) }
    }

    @Test
    fun rollback_existing() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        val toRemove = Function.forRemoval(function.identifier)
        Db.connect().use { c ->
            val delta = toRemove.findDelta(c)
            assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

            val migration = SchemaMigration(delta)
            PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_OR_UPDATE)
            assertFalse(c.functionExists(toRemove.identifier))

            migration.rollbackAll(c, PostgresqlMigrator())
            assertTrue(c.functionExists(toRemove.identifier))
        }
    }

    @Test
    fun can_fetch_the_delta_when_the_existing_matches() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        Db.connect().use { c -> assertEquals(SchemaPatchDifference.NONE, function.findDelta(c).difference) }
    }

    @Test
    fun can_detect_a_change_in_body() {
        resetWithHiloTable()
        TestSchemas.create(Function.forSql(theFunctionBody))

        val different = Function.forSql(theDifferentBody)
        Db.connect().use { c -> assertEquals(SchemaPatchDifference.UPDATE, different.findDelta(c).difference) }
    }

    @Test
    fun can_apply_the_creation_delta() {
        resetWithHiloTable()
        assertNoDeltasAfterPatching(Function.forSql(theFunctionBody))
    }

    @Test
    fun can_apply_a_changed_delta() {
        resetWithHiloTable()
        TestSchemas.create(Function.forSql(theFunctionBody))
        assertNoDeltasAfterPatching(Function.forSql(theDifferentBody))
    }

    @Test
    fun can_apply_a_changed_delta_with_different_signature() {
        resetWithHiloTable()
        TestSchemas.create(Function.forSql(theFunctionBody))
        assertNoDeltasAfterPatching(Function.forSql(theEvenDifferentBody))

        // the old overload went with the update
        assertEquals(1L, Db.scalarLong(
            "select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ? and p.proname = ?",
            SCHEMA, "mt_get_next_hi"))
    }

    @Test
    fun can_rollback_a_function_change() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)

        val different = Function.forSql(theEvenDifferentBody)
        Db.connect().use { c ->
            val migration = SchemaMigration(different.findDelta(c))
            PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_OR_UPDATE)
            migration.rollbackAll(c, PostgresqlMigrator())

            // back to the original function
            assertEquals(SchemaPatchDifference.NONE, function.findDelta(c).difference)
        }
    }

    @Test
    fun rollback_a_function_creation() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        Db.connect().use { c ->
            val migration = SchemaMigration(function.findDelta(c))
            PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_OR_UPDATE)
            assertTrue(c.functionExists(function.identifier))

            migration.rollbackAll(c, PostgresqlMigrator())
            assertFalse(c.functionExists(function.identifier))
        }
    }

    /** Not in Weasel's class: a function read back in one round trip with other objects, through SchemaMigration. */
    @Test
    fun the_function_delta_reads_both_result_sets_in_a_composite_determine() {
        resetWithHiloTable()
        val function = Function.forSql(theFunctionBody)
        TestSchemas.create(function)
        val missing = Function.forSql(theFunctionBody.replace("mt_get_next_hi", "mt_other"))
        Db.connect().use { c ->
            val migration = SchemaMigration.determine(c, function, critterstack.weasel.Sequence(DbObjectName(SCHEMA, "s1")), missing)
            assertEquals(listOf(SchemaPatchDifference.NONE, SchemaPatchDifference.CREATE, SchemaPatchDifference.CREATE), migration.deltas.map { it.difference })
        }
    }

    /** Not in Weasel's class: the update drops the old overloads with cascade, then creates the new body. */
    @Test
    fun the_update_ddl_drops_with_cascade_then_creates() {
        resetWithHiloTable()
        TestSchemas.create(Function.forSql(theFunctionBody))
        val different = Function.forSql(theEvenDifferentBody)
        val sql = Db.connect().use { c -> critterstack.weasel.SqlText().also { different.findDelta(c).writeUpdate(PostgresqlMigrator(), it) }.toString() }
        assertTrue(sql.startsWith("DROP FUNCTION IF EXISTS o6_functions.mt_get_next_hi(entity character varying) cascade;\n"), sql)
        assertTrue(sql.endsWith(theEvenDifferentBody + "\n"), sql)
    }
}
