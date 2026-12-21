package critterstack.weasel.migrations

import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaObjects
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Weasel.Postgresql.Tests `create_and_teardown_schemas`. Schemas `m6_one` / `m6_two`; the `public` row of the theory
 * uses `m6_public` instead (resetting the shared database's `public` would wipe other areas' objects). The tables are
 * [TestTable]s until the table delta lands.
 */
class create_and_teardown_schemas {
    @AfterEach
    fun tearDown() {
        for (s in listOf("m6_one", "m6_two", "m6_public", "m6_non_public")) M6.dropSchema(s)
    }

    @Test
    fun can_create_and_drop_a_schema() = Db.connect().use { conn ->
        SchemaObjects.dropSchema(conn, "m6_one")
        assertFalse("m6_one" in SchemaObjects.activeSchemaNames(conn))
        SchemaObjects.createSchema(conn, "m6_one")
        assertTrue("m6_one" in SchemaObjects.activeSchemaNames(conn))
    }

    @Test
    fun create_a_schema_on_the_fly_for_migrations() = Db.connect().use { conn ->
        SchemaObjects.dropSchema(conn, "m6_one")
        SchemaObjects.dropSchema(conn, "m6_two")
        val table1 = TestTable("m6_one", "table1").addColumn("name")
        val table2 = TestTable("m6_two", "table2").addColumn("name")

        val migration = SchemaMigration.determine(conn, table1, table2)
        assertEquals(SchemaPatchDifference.CREATE, migration.difference)
        PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE)

        assertTrue(M6.tableExists("m6_one", "table1"))
        assertTrue(M6.tableExists("m6_two", "table2"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["m6_public", "m6_non_public"])
    fun create_a_schema_on_the_fly_for_migrations_with_multiple_tables_in_the_same_schema(schemaName: String) = Db.connect().use { conn ->
        SchemaObjects.resetSchema(conn, schemaName)
        val table1 = TestTable(schemaName, "table1").addColumn("name")
        val table2 = TestTable(schemaName, "table2").addColumn("name")

        val migration = SchemaMigration.determine(conn, table1, table2)
        assertEquals(SchemaPatchDifference.CREATE, migration.difference)
        PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE)

        assertTrue(M6.tableExists(schemaName, "table1"))
        assertTrue(M6.tableExists(schemaName, "table2"))
        assertEquals(SchemaPatchDifference.NONE, SchemaMigration.determine(conn, table1, table2).difference)
    }
}
