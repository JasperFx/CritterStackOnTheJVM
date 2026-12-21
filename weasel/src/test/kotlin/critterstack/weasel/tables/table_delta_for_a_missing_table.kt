package critterstack.weasel.tables

import critterstack.weasel.schema.SchemaPatchDifference
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/table_delta_for_a_missing_table` (weasel#658): the delta of a table that is
 * not in the database answers every question rather than throwing.
 */
class table_delta_for_a_missing_table {
    private fun theExpectedTable(): Table = Table("wolverine_queue").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("body", "varchar").addIndex()
    }

    @Test
    fun the_difference_is_create() {
        assertEquals(SchemaPatchDifference.CREATE, TableDelta(theExpectedTable(), null).difference)
    }

    @Test
    fun has_changes_rather_than_throwing() {
        assertTrue(TableDelta(theExpectedTable(), null).hasChanges())
    }

    @Test
    fun has_changes_even_when_the_table_declares_nothing_at_all() {
        assertTrue(TableDelta(Table("wolverine_queue"), null).hasChanges())
    }

    @Test
    fun every_declared_item_is_missing_and_nothing_is_extra() {
        val delta = TableDelta(theExpectedTable(), null)

        assertEquals(listOf("id", "body"), delta.columns.missing.map { it.name })
        assertTrue(delta.columns.extras.isEmpty())
        assertTrue(delta.columns.different.isEmpty())

        assertEquals(1, delta.indexes.missing.size)
        assertTrue(delta.indexes.extras.isEmpty())

        assertFalse(delta.foreignKeys.hasChanges())
        assertFalse(delta.checkConstraints.hasChanges())
    }

    @Test
    fun nothing_is_withheld() {
        assertTrue(TableDelta(theExpectedTable(), null).withheldDrops.isEmpty())
    }
}
