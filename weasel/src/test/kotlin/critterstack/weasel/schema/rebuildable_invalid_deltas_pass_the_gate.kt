package critterstack.weasel.schema

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * Port of Weasel.Core.Tests `Migrations/rebuildable_invalid_deltas_pass_the_gate` (weasel#538): the gate lets through
 * an INVALID delta that rebuilds in place, below [AutoCreate.ALL], except CREATE_ONLY.
 */
class rebuildable_invalid_deltas_pass_the_gate {
    private class RebuildableDelta(override val canRebuildInPlace: Boolean, name: String = "fake") :
        FakeDelta(SchemaPatchDifference.INVALID, FakeSchemaObject("public", name), name, update = "rebuild"), SchemaObjectDeltaWithRebuild

    @ParameterizedTest
    @EnumSource(AutoCreate::class, names = ["ALL", "CREATE_OR_UPDATE"])
    fun a_rebuildable_invalid_is_permitted(autoCreate: AutoCreate) {
        assertDoesNotThrow { SchemaMigration(RebuildableDelta(true)).assertPatchingIsValid(autoCreate) }
    }

    /** A rebuild recreates an object that is already there: an update, which CREATE_ONLY refuses. */
    @Test
    fun create_only_still_refuses_a_rebuildable_invalid() {
        assertThrows(SchemaMigrationException::class.java) { SchemaMigration(RebuildableDelta(true)).assertPatchingIsValid(AutoCreate.CREATE_ONLY) }
    }

    /** Narrowed, not opened. */
    @ParameterizedTest
    @EnumSource(AutoCreate::class, names = ["CREATE_OR_UPDATE", "CREATE_ONLY"])
    fun an_invalid_delta_that_cannot_rebuild_is_still_refused(autoCreate: AutoCreate) {
        assertThrows(SchemaMigrationException::class.java) { SchemaMigration(RebuildableDelta(false)).assertPatchingIsValid(autoCreate) }
    }

    @Test
    fun a_plain_invalid_delta_is_still_refused() {
        val migration = SchemaMigration(SimpleSchemaObjectDelta(FakeSchemaObject(), SchemaPatchDifference.INVALID))
        assertThrows(SchemaMigrationException::class.java) { migration.assertPatchingIsValid(AutoCreate.CREATE_OR_UPDATE) }
    }

    @Test
    fun a_mixed_migration_is_refused_and_names_only_the_stuck_delta() {
        val migration = SchemaMigration(listOf(RebuildableDelta(true, "rebuildable"), RebuildableDelta(false, "stuck")))
        val ex = assertThrows(SchemaMigrationException::class.java) { migration.assertPatchingIsValid(AutoCreate.CREATE_OR_UPDATE) }
        assertTrue(ex.message!!.contains("stuck"))
        assertFalse(ex.message!!.contains("rebuildable"))
    }
}
