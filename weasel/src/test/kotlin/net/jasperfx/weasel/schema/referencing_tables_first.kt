package net.jasperfx.weasel.schema

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.tables.ForeignKey
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Core.Tests `referencing_tables_first` (weasel#890): the order managed tenant partitions remove a
 * tenant's data in. The SQL Server row is not PostgreSQL's (ledger).
 */
class referencing_tables_first {
    private fun table(name: String, vararg references: String): Table {
        val table = Table("public.$name")
        table.addColumn("tenant_id", "varchar").asPrimaryKey()
        table.addColumn("id", "integer").asPrimaryKey()
        for (referenced in references) {
            table.foreignKeys += ForeignKey("fk_${name}_$referenced").apply {
                columnNames = listOf("tenant_id", "${referenced}_id")
                linkedNames = listOf("tenant_id", "id")
                linkedTable = DbObjectName("public", referenced)
            }
        }
        return table
    }

    private fun sorted(vararg tables: Table): List<String> = ReferencingTablesFirst.sort(tables.toList()).map { it.identifier.name.value }

    @Test
    fun a_referencing_table_comes_before_the_table_it_references() {
        assertEquals(listOf("orders", "customer"), sorted(table("customer"), table("orders", "customer")))
    }

    @Test
    fun a_chain_of_references_is_removed_from_the_end() {
        assertEquals(listOf("line_item", "orders", "customer"), sorted(table("customer"), table("orders", "customer"), table("line_item", "orders")))
    }

    @Test
    fun a_table_referencing_two_tables_comes_before_both() {
        assertEquals(listOf("orders", "customer", "product"), sorted(table("customer"), table("product"), table("orders", "customer", "product")))
    }

    @Test
    fun unrelated_tables_keep_their_order() {
        assertEquals(listOf("alpha", "beta", "gamma"), sorted(table("alpha"), table("beta"), table("gamma")))
        assertEquals(listOf("alpha", "orders", "customer", "beta", "gamma"),
            sorted(table("alpha"), table("customer"), table("beta"), table("orders", "customer"), table("gamma")))
    }

    @Test
    fun a_self_reference_does_not_affect_the_order_and_does_not_throw() {
        assertEquals(listOf("leaf", "node"), sorted(table("node", "node"), table("leaf", "node")))
        assertEquals(listOf("node"), sorted(table("node", "node")))
    }

    @Test
    fun a_cycle_is_broken_rather_than_refused() {
        val result = sorted(table("chicken", "egg"), table("egg", "chicken"))
        assertEquals(setOf("egg", "chicken"), result.toSet())
        assertEquals(2, result.size)

        assertEquals(listOf("egg", "chicken", "barn", "farm"),
            sorted(table("chicken", "egg"), table("egg", "chicken"), table("farm"), table("barn", "farm")))
    }

    @Test
    fun a_reference_to_a_table_outside_the_set_is_ignored() {
        assertEquals(listOf("orders", "customer"), sorted(table("orders", "elsewhere"), table("customer")))
    }

    /**
     * Adapted: Weasel matches `PUBLIC.Customer` to `public.customer` ignoring case. On PostgreSQL those are different
     * tables (`"PUBLIC"."Customer"`), and the port's [DbObjectName] equality is exact, so the key does not order the
     * pair: the tables keep their order. A key naming the table exactly does.
     */
    @Test
    fun the_linked_table_matches_regardless_of_case() {
        val orders = table("orders")
        orders.foreignKeys += ForeignKey("fk_orders_customer").apply {
            columnNames = listOf("tenant_id", "customer_id")
            linkedNames = listOf("tenant_id", "id")
            linkedTable = DbObjectName("PUBLIC", "Customer")
        }
        assertEquals(listOf("customer", "orders"), sorted(table("customer"), orders))

        orders.foreignKeys.single().linkedTable = DbObjectName("public", "customer")
        assertEquals(listOf("orders", "customer"), sorted(table("customer"), orders))
    }
}
