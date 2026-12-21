package critterstack.weasel.tables

import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas.assertNoDeltasAfterPatching
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.tables.Deltas.findDelta
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/column_drift_detection` (issue #6), in the schema `t6_column_drift`:
 * opt-in `detectColumnDrift` compares defaults and nullability and corrects them with ALTER COLUMN.
 */
class column_drift_detection {
    companion object {
        const val SCHEMA = "t6_column_drift"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    private fun theTable(): Table {
        val table = Table("$SCHEMA.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("status", "varchar")
        table.columnFor("status")!!.defaultExpression = "'pending'"
        table.columnFor("status")!!.allowNulls = false
        table.addColumn("score", "integer")
        table.columnFor("score")!!.defaultExpression = "42"
        table.detectColumnDrift = true
        return table
    }

    @Test
    fun no_drift_is_no_delta() {
        val table = theTable()
        createInDatabase(table)
        assertEquals(SchemaPatchDifference.NONE, findDelta(table).difference)
    }

    @Test
    fun off_by_default_ignores_drift() {
        val table = theTable()
        createInDatabase(table)
        Db.exec("alter table t6_column_drift.people alter column score set default 99;")

        table.detectColumnDrift = false
        assertEquals(SchemaPatchDifference.NONE, findDelta(table).difference)
    }

    @Test
    fun detects_and_corrects_changed_default() {
        val table = theTable()
        createInDatabase(table)
        Db.exec("alter table t6_column_drift.people alter column score set default 99;")

        assertEquals(SchemaPatchDifference.UPDATE, findDelta(table).difference)
        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun detects_and_corrects_dropped_default() {
        val table = theTable()
        createInDatabase(table)
        Db.exec("alter table t6_column_drift.people alter column status drop default;")

        assertEquals(SchemaPatchDifference.UPDATE, findDelta(table).difference)
        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun detects_and_corrects_nullability_drift() {
        val table = theTable()
        createInDatabase(table)
        Db.exec("alter table t6_column_drift.people alter column status drop not null;")

        assertEquals(SchemaPatchDifference.UPDATE, findDelta(table).difference)
        assertNoDeltasAfterPatching(table)
    }
}
