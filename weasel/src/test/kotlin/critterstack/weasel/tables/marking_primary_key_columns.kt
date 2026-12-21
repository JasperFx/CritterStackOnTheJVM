package critterstack.weasel.tables

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of Weasel.Postgresql.Tests `Tables/marking_primary_key_columns` (weasel#307). */
class marking_primary_key_columns {
    @Test
    fun ignores_pk_names_with_no_matching_column() {
        val table = Table("public.mt_thing")
        table.addColumn("id", "uuid")
        table.addColumn("tenant_id", "varchar")

        // "ghost" has no matching column: a torn catalog read under concurrent DDL
        assertDoesNotThrow { Table.markPrimaryKeyColumns(table, listOf("id", "tenant_id", "ghost")) }

        assertTrue(table.columnFor("id")!!.isPrimaryKey)
        assertTrue(table.columnFor("tenant_id")!!.isPrimaryKey)
        assertNull(table.columnFor("ghost"))
    }

    @Test
    fun marks_only_the_present_primary_key_columns() {
        val table = Table("public.mt_thing")
        table.addColumn("id", "uuid")
        table.addColumn("name", "varchar")

        Table.markPrimaryKeyColumns(table, listOf("id"))

        assertTrue(table.columnFor("id")!!.isPrimaryKey)
        assertFalse(table.columnFor("name")!!.isPrimaryKey)
    }
}
