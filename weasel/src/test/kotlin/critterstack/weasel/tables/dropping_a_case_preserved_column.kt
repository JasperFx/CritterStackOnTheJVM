package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.tables.Deltas.fetchExisting
import critterstack.weasel.tables.Deltas.findDelta
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/dropping_a_case_preserved_column` (weasel#627), in the schema
 * `t6_drop_case`. A column read back keeps the catalog's spelling, so a drop names the column PostgreSQL holds.
 */
class dropping_a_case_preserved_column {
    companion object {
        const val SCHEMA = "t6_drop_case"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun caseSensitiveTable(vararg columns: String): Table {
        val table = Table(DbObjectName(SCHEMA, "Orders"))
        table.preserveIdentifierCase = true
        table.addColumn("Id", "uuid").asPrimaryKey()
        for (column in columns) table.addColumn(column, "varchar")
        return table
    }

    @Test
    fun renders_the_drop_with_the_identifier_the_catalog_holds() {
        createInDatabase(caseSensitiveTable("Customer", "Total_Amount"))

        // The same table, minus one column: Total_Amount is now an extra
        val delta = findDelta(caseSensitiveTable("Customer"))
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)
        assertEquals("Total_Amount", delta.columns.extras.single().name)

        val sql = SqlText().also { delta.writeUpdate(PostgresqlMigrator(), it) }.toString()
        assertTrue(sql.contains("drop column \"Total_Amount\";"), sql)
    }

    @Test
    fun applies_the_drop_against_a_case_sensitive_table() {
        createInDatabase(caseSensitiveTable("Customer", "Total_Amount"))

        val expected = caseSensitiveTable("Customer")
        createInDatabase(expected)

        assertEquals(listOf("Id", "Customer"), fetchExisting(expected)!!.columns.map { it.name })
        assertEquals(SchemaPatchDifference.NONE, findDelta(expected).difference)
    }

    /**
     * Name pairing is case-insensitive (weasel#224), so a table holding both spellings cannot be paired and is refused
     * rather than migrated wrongly. Weasel throws `ArgumentException`; the port `IllegalArgumentException`.
     */
    @Test
    fun a_table_carrying_both_spellings_is_refused_rather_than_migrated() {
        createInDatabase(caseSensitiveTable("Customer", "Total_Amount", "total_amount"))

        val expected = caseSensitiveTable("Customer", "total_amount")
        assertThrows(IllegalArgumentException::class.java) { findDelta(expected) }
    }

    @Test
    fun reads_the_catalog_spelling_back_onto_the_existing_table() {
        val table = caseSensitiveTable("Customer", "Total_Amount")
        createInDatabase(table)

        val actual = fetchExisting(table)!!
        assertEquals(listOf("Id", "Customer", "Total_Amount"), actual.columns.map { it.name })
        assertEquals("\"Total_Amount\"", actual.columnFor("Total_Amount")!!.quotedName)

        assertNotNull(actual.columnFor("total_amount"))
        assertEquals(SchemaPatchDifference.NONE, findDelta(table).difference)
    }

    @Test
    fun a_lowercase_table_reads_back_exactly_as_before() {
        val table = Table(DbObjectName(SCHEMA, "plain_orders"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("Customer", "varchar")
        createInDatabase(table)

        assertEquals(listOf("id", "customer"), fetchExisting(table)!!.columns.map { it.name })
    }
}
