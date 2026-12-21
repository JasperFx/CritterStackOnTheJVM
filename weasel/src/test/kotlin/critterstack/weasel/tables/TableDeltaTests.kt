package critterstack.weasel.tables

import critterstack.weasel.schema.SchemaPatchDifference
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of Weasel.Postgresql.Tests `Tables/TableDeltaTests` (issue #6): deltas between two in-memory tables. */
class TableDeltaTests {
    @Test
    fun invalid_if_any_new_columns_cannot_be_added() {
        val expected = Table("people")
        expected.addColumn("id", "integer").asPrimaryKey()
        expected.addColumn(CannotAddColumn("foo", "varchar"))

        val actual = Table("people")
        actual.addColumn("id", "integer").asPrimaryKey()

        assertEquals(SchemaPatchDifference.INVALID, TableDelta(expected, actual).difference)
    }

    @Test
    fun invalid_if_any_new_columns_cannot_be_modified() {
        val expected = Table("people")
        expected.addColumn("id", "integer").asPrimaryKey()
        expected.addColumn(CannotAddColumn("foo", "varchar"))

        val actual = Table("people")
        actual.addColumn("id", "integer").asPrimaryKey()
        actual.addColumn(CannotAddColumn("foo", "int"))

        assertEquals(SchemaPatchDifference.INVALID, TableDelta(expected, actual).difference)
    }

    /**
     * weasel#399: a subclass's `equals` override is the seam that declares a wider actual column acceptable (Marten's
     * integer `mt_version` over an existing bigint). The delta must compare through it.
     */
    @Test
    fun a_subclass_equality_override_decides_whether_a_column_matches() {
        val expected = Table("people")
        expected.addColumn("id", "integer").asPrimaryKey()
        expected.addColumn(ToleratesWiderColumn("mt_version", "integer"))

        val actual = Table("people")
        actual.addColumn("id", "integer").asPrimaryKey()
        actual.addColumn(TableColumn("mt_version", "bigint"))

        val delta = TableDelta(expected, actual)
        assertTrue(delta.columns.matched.any { it.name == "mt_version" })
        assertTrue(delta.columns.different.isEmpty())
        assertEquals(SchemaPatchDifference.NONE, delta.difference)
    }

    @Test
    fun a_subclass_equality_override_that_rejects_still_reports_a_difference() {
        val expected = Table("people")
        expected.addColumn("id", "integer").asPrimaryKey()
        expected.addColumn(ToleratesWiderColumn("mt_version", "integer"))

        // uuid is not the tolerated type, so the override falls through to the base comparison
        val actual = Table("people")
        actual.addColumn("id", "integer").asPrimaryKey()
        actual.addColumn(TableColumn("mt_version", "uuid"))

        assertTrue(TableDelta(expected, actual).columns.different.any { it.expected.name == "mt_version" })
    }

    /** Mirrors Marten's RevisionColumn: an integer column that accepts an on-disk bigint. */
    class ToleratesWiderColumn(name: String, type: String) : TableColumn(name, type) {
        override fun equals(other: Any?): Boolean {
            if (other is TableColumn && name.equals(other.name, ignoreCase = true) && other.rawType().equals("bigint", ignoreCase = true)) return true
            return super.equals(other)
        }

        override fun hashCode(): Int = super.hashCode()
    }

    class CannotAddColumn(name: String, type: String) : TableColumn(name, type) {
        override fun canAdd(): Boolean = false
        override fun canAlter(actual: TableColumn): Boolean = false
    }
}
