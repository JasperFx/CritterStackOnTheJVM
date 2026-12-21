package critterstack.weasel.tables

import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SqlFormatting
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Core.Tests `check_constraint_conformance` (weasel#488), the PostgreSQL row: a check constraint is
 * kept and written. The refusal rows belong to providers the port does not have.
 */
class check_constraint_conformance {
    private fun ordersTable(): Table = Table("public.orders").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("quantity", "integer")
    }

    @Test
    fun a_check_constraint_is_kept_or_refused_but_never_ignored() {
        val table = ordersTable()
        table.addCheckConstraint("ck_orders_qty", "quantity > 0")
        assertEquals(1, table.checkConstraints.size)
    }

    @Test
    fun a_provider_that_emits_them_still_writes_it_into_the_ddl() {
        val table = ordersTable()
        table.addCheckConstraint("ck_orders_qty", "quantity > 0")

        val writer = SqlText()
        table.writeCreateStatement(PostgresqlMigrator(SqlFormatting.CONCISE), writer)
        assertTrue(writer.toString().contains("CONSTRAINT ck_orders_qty CHECK (quantity > 0)"))
    }

    @Test
    fun a_check_constraint_needs_a_name_and_an_expression() {
        assertThrows(IllegalArgumentException::class.java) { CheckConstraint(" ", "quantity > 0") }
        assertThrows(IllegalArgumentException::class.java) { CheckConstraint("ck", " ") }
    }
}
