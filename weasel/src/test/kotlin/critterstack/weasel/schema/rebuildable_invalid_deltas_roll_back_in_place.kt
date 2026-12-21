package critterstack.weasel.schema

import critterstack.weasel.SqlText
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Core.Tests `Migrations/rebuildable_invalid_deltas_roll_back_in_place`: an INVALID delta that rebuilt
 * in place is rolled back by its reverse rebuild, not dropped and recreated empty. Weasel writes the rollback with
 * its SQLite migrator; any migrator writes it here.
 */
class rebuildable_invalid_deltas_roll_back_in_place {
    private class RebuildingDelta(override val canRebuildInPlace: Boolean) :
        FakeDelta(SchemaPatchDifference.INVALID, FakeSchemaObject("public", "things", create = "create", drop = "drop"),
            update = "rebuild", rollback = "reverse rebuild", restoration = "create previous"),
        SchemaObjectDeltaWithRebuild

    private fun rollbackOf(delta: SchemaObjectDelta): String = SqlText().also { SchemaMigration(delta).writeAllRollbacks(it, PostgresqlMigrator()) }.toString()

    @Test
    fun a_rebuilt_object_is_rolled_back_by_its_own_reverse_rebuild() {
        val rollback = rollbackOf(RebuildingDelta(true))
        assertTrue(rollback.contains("reverse rebuild"))
        assertFalse(rollback.contains("drop"))
        assertFalse(rollback.contains("create previous"))
    }

    /** One that cannot rebuild was dropped and created going forward, so going back is still the drop and the previous shape. */
    @Test
    fun an_invalid_delta_that_cannot_rebuild_is_still_dropped_and_recreated() {
        val rollback = rollbackOf(RebuildingDelta(false))
        assertTrue(rollback.contains("drop"))
        assertTrue(rollback.contains("create previous"))
        assertFalse(rollback.contains("reverse rebuild"))
    }
}
