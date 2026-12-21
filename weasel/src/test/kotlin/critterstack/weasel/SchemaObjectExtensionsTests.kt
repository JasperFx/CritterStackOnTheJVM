package critterstack.weasel

import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `SchemaObjectExtensionsTests`: the connection helpers in `SchemaObjects.kt`, in the
 * schemas `o6_extensions` and `o6_ext_one/two/three` (Weasel's `extensions`, `ext_one`, …).
 */
class SchemaObjectExtensionsTests {
    companion object {
        const val SCHEMA = "o6_extensions"

        @JvmStatic @AfterAll fun drop() = Db.connect().use { c ->
            for (s in listOf(SCHEMA, "o6_ext_one", "o6_ext_two", "o6_ext_three")) c.dropSchema(s)
        }

        private fun table(name: String) = Table(name).apply { addColumn("id", "integer") }
    }

    @Test
    fun ensure_schema_exists() {
        Db.connect().use { c ->
            c.resetSchema(SCHEMA)
            for (s in listOf("o6_ext_one", "o6_ext_two", "o6_ext_three")) c.dropSchema(s)

            val schemaNames = c.activeSchemaNames()
            assertFalse(schemaNames.contains("o6_ext_one"))
            assertFalse(schemaNames.contains("o6_ext_two"))
            assertFalse(schemaNames.contains("o6_ext_three"))

            c.ensureSchemaExists("o6_ext_one")
            c.ensureSchemaExists("o6_ext_one")
            c.ensureSchemaExists("o6_ext_one")

            assertTrue(c.activeSchemaNames().contains("o6_ext_one"))
        }
    }

    @Test
    fun existing_tables() {
        Db.connect().use { c ->
            c.resetSchema(SCHEMA)
            val tables = (1..4).map { table("o6_extensions.table$it") }
            tables.forEach { it.create(c) }

            val existing = c.existingTables()
            tables.forEach { assertTrue(existing.contains(it.identifier), it.identifier.qualifiedName) }
            assertEquals(4, c.existingTables(schemas = listOf(SCHEMA)).size)
        }
    }

    @Test
    fun existing_tables_with_schemas() {
        Db.connect().use { c ->
            c.resetSchema(SCHEMA)
            val tables = (1..4).map { table("o6_extensions.table$it") }
            tables.forEach { it.create(c) }

            val existing = c.existingTables(schemas = listOf(SCHEMA))
            tables.forEach { assertTrue(existing.contains(it.identifier), it.identifier.qualifiedName) }
            assertEquals(4, existing.size)
        }
    }

    @Test
    fun existing_tables_with_schemas_and_name_pattern() {
        Db.connect().use { c ->
            c.resetSchema(SCHEMA)
            val table1 = table("o6_extensions.mt_table1")
            val table3 = table("o6_extensions.mt_table3")
            listOf(table1, table("o6_extensions.table2"), table3, table("o6_extensions.table4")).forEach { it.create(c) }

            val existing = c.existingTables("mt_%", listOf(SCHEMA))
            assertTrue(existing.contains(table1.identifier))
            assertTrue(existing.contains(table3.identifier))
            assertEquals(2, existing.size)
        }
    }

    /** Not in Weasel's class: a schema name that needs quoting goes through every helper as a name, never as SQL. */
    @Test
    fun schema_helpers_quote_the_name() {
        Db.connect().use { c ->
            val odd = "o6_ext \"Odd\"; drop schema o6_extensions cascade; --"
            c.resetSchema(SCHEMA)
            c.ensureSchemaExists(odd)
            assertTrue(c.activeSchemaNames().contains(odd))
            assertTrue(c.activeSchemaNames().contains(SCHEMA))
            c.dropSchema(odd)
            assertFalse(c.activeSchemaNames().contains(odd))
        }
    }
}
