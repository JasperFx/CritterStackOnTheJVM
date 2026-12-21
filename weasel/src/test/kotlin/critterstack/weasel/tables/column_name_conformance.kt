package critterstack.weasel.tables

import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SqlFormatting
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of Weasel.Core.Tests `column_name_conformance` (weasel#458), the PostgreSQL row. */
class column_name_conformance {
    private fun orders(): Table = Table("public.orders")

    @Test
    fun a_space_in_a_column_name_is_not_rewritten() {
        val table = orders()
        table.addColumn("Order Date", "timestamp")
        assertEquals("order date", table.columns.single().name)
    }

    @Test
    fun an_index_over_a_spaced_column_references_the_column_that_exists() {
        val table = orders()
        table.addColumn("Order Date", "timestamp")
        table.addIndex("ix_orders_date", "Order Date")

        val created = table.columns.single().name
        val referenced = (table.indexes.single() as IndexDefinition).columns.single()
        assertTrue(referenced.equals(created, ignoreCase = true))
    }

    @Test
    fun a_foreign_key_over_a_spaced_column_references_the_column_that_exists() {
        val table = orders()
        table.addColumn("Customer Id", "integer")
        table.addForeignKey("fk_orders_customer", table.identifier, listOf("Customer Id"), listOf("id"))

        assertTrue(table.foreignKeys.single().columnNames.single().equals(table.columns.single().name, ignoreCase = true))
    }

    @Test
    fun a_primary_key_over_a_spaced_column_references_the_column_that_exists() {
        val table = orders()
        table.addColumn("Order Id", "integer").asPrimaryKey()
        assertEquals(table.columns.single().name, table.primaryKeyColumns.single())
    }

    /** Weasel's version also adds an index over the column; the index's text is the index port's. */
    @Test
    fun the_generated_ddl_names_the_same_column_everywhere() {
        val table = orders()
        table.addColumn("Order Id", "integer").asPrimaryKey()
        table.addColumn("Order Date", "timestamp")

        val ddl = SqlText().also { table.writeCreateStatement(PostgresqlMigrator(SqlFormatting.CONCISE), it) }.toString()
        assertFalse(ddl.contains("Order_Date", ignoreCase = true))
        assertTrue(ddl.contains("\"order date\" timestamp"))
        assertTrue(ddl.contains("PRIMARY KEY (\"order id\")"))
    }
}
