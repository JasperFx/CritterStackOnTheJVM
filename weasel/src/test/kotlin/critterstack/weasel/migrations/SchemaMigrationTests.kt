package critterstack.weasel.migrations

import critterstack.weasel.SqlText
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaMigrationException
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SchemaPatchDifference.CREATE
import critterstack.weasel.schema.SchemaPatchDifference.INVALID
import critterstack.weasel.schema.SchemaPatchDifference.NONE
import critterstack.weasel.schema.SchemaPatchDifference.UPDATE
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** Weasel.Postgresql.Tests `SchemaMigrationTests`: recording fakes in place of NSubstitute. */
class SchemaMigrationTests {
    private fun migrationFor(vararg differences: SchemaPatchDifference) = SchemaMigration(differences.map { RecordingDelta(it) })

    @ParameterizedTest
    @MethodSource("validCases")
    fun valid_asserts(autoCreate: AutoCreate, differences: List<SchemaPatchDifference>) {
        migrationFor(*differences.toTypedArray()).assertPatchingIsValid(autoCreate) // nothing thrown
    }

    @ParameterizedTest
    @MethodSource("invalidCases")
    fun invalid_asserts(autoCreate: AutoCreate, differences: List<SchemaPatchDifference>) {
        assertThrows<SchemaMigrationException> { migrationFor(*differences.toTypedArray()).assertPatchingIsValid(autoCreate) }
    }

    @Test
    fun difference_is_none_by_default() {
        assertEquals(NONE, migrationFor().difference)
    }

    @Test
    fun none_if_no_changes_detected() {
        assertEquals(NONE, migrationFor(NONE, NONE).difference)
    }

    @Test
    fun translates_the_file_name() {
        assertEquals("update.drop.sql", SchemaMigration.toDropFileName("update.sql"))
        assertEquals("1.update.drop.sql", SchemaMigration.toDropFileName("1.update.sql"))
        assertEquals("folder\\1.update.drop.sql", SchemaMigration.toDropFileName("folder\\1.update.sql"))
        assertEquals("folder/1.update.drop.sql", SchemaMigration.toDropFileName("folder/1.update.sql"))
    }

    @Test
    fun writing_out_updates_when_schema_object_is_invalid() {
        val migration = migrationFor(INVALID)
        val delta = migration.deltas.single() as RecordingDelta
        migration.writeAllUpdates(SqlText(), PostgresqlMigrator(), AutoCreate.ALL)

        assertFalse("update" in delta.calls)
        assertEquals(listOf("drop", "create"), delta.schemaObject.calls)
    }

    @Test
    fun writing_out_updates_when_schema_object_is_create() {
        val migration = migrationFor(CREATE)
        val delta = migration.deltas.single() as RecordingDelta
        migration.writeAllUpdates(SqlText(), PostgresqlMigrator(), AutoCreate.ALL)

        assertFalse("update" in delta.calls)
        assertEquals(listOf("create"), delta.schemaObject.calls)
    }

    @Test
    fun writing_out_updates_when_schema_object_is_update() {
        val migration = migrationFor(UPDATE)
        val delta = migration.deltas.single() as RecordingDelta
        migration.writeAllUpdates(SqlText(), PostgresqlMigrator(), AutoCreate.ALL)

        assertTrue("update" in delta.calls)
        assertEquals(emptyList<String>(), delta.schemaObject.calls)
    }

    companion object {
        private fun case(autoCreate: AutoCreate, vararg differences: SchemaPatchDifference) = Arguments.of(autoCreate, differences.toList())

        @JvmStatic
        fun validCases() = listOf(
            case(AutoCreate.ALL, NONE, NONE, NONE),
            case(AutoCreate.ALL, INVALID, NONE, NONE),
            case(AutoCreate.ALL, CREATE, NONE, NONE),
            case(AutoCreate.ALL, UPDATE, NONE, NONE),
            case(AutoCreate.NONE, NONE, NONE, NONE),
            case(AutoCreate.NONE, CREATE, NONE, NONE),
            case(AutoCreate.NONE, UPDATE, NONE, NONE),
            case(AutoCreate.CREATE_ONLY, NONE, NONE, NONE),
            case(AutoCreate.CREATE_ONLY, CREATE, NONE, NONE),
            case(AutoCreate.CREATE_ONLY, CREATE, CREATE, NONE),
            case(AutoCreate.CREATE_OR_UPDATE, NONE, NONE, NONE),
            case(AutoCreate.CREATE_OR_UPDATE, CREATE, NONE, NONE),
            case(AutoCreate.CREATE_OR_UPDATE, UPDATE, NONE, NONE),
            case(AutoCreate.CREATE_OR_UPDATE, UPDATE, CREATE, NONE),
        )

        @JvmStatic
        fun invalidCases() = listOf(
            case(AutoCreate.CREATE_ONLY, UPDATE, NONE, NONE),
            case(AutoCreate.CREATE_ONLY, INVALID, NONE, NONE),
            case(AutoCreate.CREATE_OR_UPDATE, INVALID, NONE, NONE),
            case(AutoCreate.CREATE_OR_UPDATE, CREATE, INVALID, NONE),
            case(AutoCreate.CREATE_OR_UPDATE, UPDATE, INVALID, NONE),
            case(AutoCreate.CREATE_OR_UPDATE, UPDATE, CREATE, INVALID),
        )
    }
}
