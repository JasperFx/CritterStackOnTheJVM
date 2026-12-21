package critterstack.weasel.tables

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of Weasel.Core.Tests `primary_key_order_is_honoured_by_every_provider`, the PostgreSQL rows (weasel#517). */
class primary_key_order_is_honoured_by_every_provider {
    private fun compositeKeyTable(): Table = Table("test.thing").apply {
        for (name in listOf("a", "b", "c")) addColumn(name, "integer").asPrimaryKey()
    }

    @Test
    fun the_unpinned_key_is_the_order_the_columns_were_flagged_in() {
        assertEquals(listOf("a", "b", "c"), compositeKeyTable().primaryKeyColumns)
    }

    @Test
    fun a_pin_reorders_the_key_on_every_provider() {
        val table = compositeKeyTable()
        table.setPrimaryKeyOrder(listOf("c", "a", "b"))
        assertEquals(listOf("c", "a", "b"), table.primaryKeyColumns)
    }

    /** Not in Weasel's class: the pinned order is the order the DDL and the default name use. */
    @Test
    fun a_pin_reorders_the_ddl_and_the_default_name() {
        val table = compositeKeyTable()
        table.setPrimaryKeyOrder("c", "a", "b")
        assertEquals("pkey_thing_c_a_b", table.primaryKeyName)
        assertTrue(table.toBasicCreateTableSql().contains("CONSTRAINT pkey_thing_c_a_b PRIMARY KEY (c, a, b)"))
    }

    @Test
    fun clearing_the_pin_restores_the_flagged_order_on_every_provider() {
        val table = compositeKeyTable()
        table.setPrimaryKeyOrder(listOf("c", "a", "b"))
        table.setPrimaryKeyOrder(emptyList())

        assertFalse(table.hasExplicitPrimaryKeyOrder)
        assertEquals(listOf("a", "b", "c"), table.primaryKeyColumns)
    }

    @Test
    fun a_pin_cannot_resurrect_a_column_that_is_no_longer_in_the_key() {
        val table = compositeKeyTable()
        table.setPrimaryKeyOrder(listOf("c", "a", "b"))
        table.removeColumn("a")
        assertEquals(listOf("c", "b"), table.primaryKeyColumns)
    }

    @Test
    fun a_pin_that_repeats_a_column_is_rejected() {
        val e = assertThrows(IllegalArgumentException::class.java) { compositeKeyTable().setPrimaryKeyOrder(listOf("a", "a", "b")) }
        assertTrue(e.message!!.contains("repeats"))
    }

    @Test
    fun a_pin_naming_a_column_outside_the_key_is_rejected() {
        val e = assertThrows(IllegalArgumentException::class.java) { compositeKeyTable().setPrimaryKeyOrder(listOf("a", "b", "nope")) }
        assertTrue(e.message!!.contains("nope"))
    }

    @Test
    fun a_partial_pin_is_rejected() {
        val e = assertThrows(IllegalArgumentException::class.java) { compositeKeyTable().setPrimaryKeyOrder(listOf("a", "b")) }
        assertTrue(e.message!!.contains("2 of 3"))
    }

    @Test
    fun an_unpinned_table_reports_no_explicit_order() {
        val table = compositeKeyTable()
        assertFalse(table.hasExplicitPrimaryKeyOrder)
        table.setPrimaryKeyOrder(listOf("c", "a", "b"))
        assertTrue(table.hasExplicitPrimaryKeyOrder)
    }
}
