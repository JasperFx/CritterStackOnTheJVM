package net.jasperfx.weasel.schema

import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.sql.Connection

/**
 * Port of Weasel.Core.Tests `destructive_change_warnings` (weasel#600). An INVALID delta that cannot rebuild is
 * dropped and recreated under [AutoCreate.ALL]: warned about before anything runs, and refused when
 * [Migrator.refuseDestructiveChanges] is set. Weasel's names are spelled the JVM way in the messages
 * (`AutoCreate.CREATE_OR_UPDATE`, `refuseDestructiveChanges`).
 */
class destructive_change_warnings {
    private val documents = FakeSchemaObject("things", "documents", create = "CREATE TABLE things.documents;", drop = "DROP TABLE things.documents;")

    private fun fakeDelta(difference: SchemaPatchDifference) = FakeDelta(difference, documents, "FakeDelta for things.documents", update = "-- rebuilt in place")

    private inner class ReasonedDelta : FakeDelta(SchemaPatchDifference.INVALID, documents, "FakeDelta for things.documents", update = "-- rebuilt in place"),
        SchemaObjectDeltaWithReason {
        override val invalidReason: String = "column 'amount' cannot be altered in place"
    }

    private inner class RebuildableDelta : FakeDelta(SchemaPatchDifference.INVALID, documents, "FakeDelta for things.documents", update = "-- rebuilt in place"),
        SchemaObjectDeltaWithRebuild {
        override val canRebuildInPlace: Boolean = true
    }

    private class RecordingLogger : MigrationLogger {
        val events = ArrayList<String>()
        override fun sqlExecuted(sql: String) { events += "SQL: $sql" }
        override fun destructiveChange(description: String) { events += "WARN: $description" }
    }

    /** Runs nothing: records that the statements reached execution, after any warning. */
    private class RecordingMigrator : Migrator() {
        override fun executeDelta(migration: SchemaMigration, conn: Connection, autoCreate: AutoCreate, logger: MigrationLogger) {
            val writer = SqlText()
            migration.writeAllUpdates(writer, this, autoCreate)
            logger.sqlExecuted(writer.toString())
        }
    }

    @Test
    fun a_rebuildable_delta_is_not_a_destructive_change() {
        assertFalse(DestructiveChange.dropsAndRecreates(RebuildableDelta()))
        assertFalse(DestructiveChange.dropsAndRecreates(fakeDelta(SchemaPatchDifference.UPDATE)))
        assertTrue(DestructiveChange.dropsAndRecreates(fakeDelta(SchemaPatchDifference.INVALID)))
    }

    /** Adapted: the way out is `SchemaMigration.writeAllUpdates` and `AutoCreate.CREATE_OR_UPDATE` (Weasel: `db-patch`). */
    @Test
    fun the_warning_names_the_object_the_reason_and_the_way_out() {
        val description = DestructiveChange.describe(ReasonedDelta())
        assertTrue(description.contains("things.documents"))
        assertTrue(description.contains("column 'amount' cannot be altered in place"))
        assertTrue(description.contains("any rows in it will be lost"))
        assertTrue(description.contains("SchemaMigration.writeAllUpdates"))
        assertTrue(description.contains("AutoCreate.CREATE_OR_UPDATE"))
    }

    @Test
    fun a_delta_with_no_reason_still_gets_a_description() {
        assertTrue(DestructiveChange.describe(fakeDelta(SchemaPatchDifference.INVALID)).contains("the change cannot be expressed as an ALTER"))
    }

    @Test
    fun the_warning_is_logged_before_any_statement_runs() {
        val logger = RecordingLogger()
        Db.connect().use { RecordingMigrator().applyAll(it, SchemaMigration(ReasonedDelta()), AutoCreate.ALL, logger) }

        // Before, not alongside: the DDL used to be the only notice, and by then the DROP had run
        assertTrue(logger.events[0].startsWith("WARN: "))
        assertTrue(logger.events[0].contains("things.documents"))
        assertTrue(logger.events[1].startsWith("SQL: "))
    }

    @Test
    fun nothing_is_warned_about_a_delta_that_rebuilds_in_place() {
        val logger = RecordingLogger()
        Db.connect().use { RecordingMigrator().applyAll(it, SchemaMigration(RebuildableDelta()), AutoCreate.ALL, logger) }
        assertTrue(logger.events.none { it.startsWith("WARN: ") })
    }

    @Test
    fun refuse_destructive_changes_turns_the_drop_into_a_refusal() {
        val migrator = Migrator()
        migrator.refuseDestructiveChanges = true

        val ex = assertThrows(SchemaMigrationException::class.java) { migrator.writeUpdate(SqlText(), ReasonedDelta()) }
        assertTrue(ex.message!!.contains("things.documents"))
        assertTrue(ex.message!!.contains("column 'amount' cannot be altered in place"))
        assertTrue(ex.message!!.contains("refuseDestructiveChanges"))
    }

    /** The flag is about data loss, not about INVALID: a rebuild in place loses nothing and still runs. */
    @Test
    fun refuse_destructive_changes_still_allows_a_rebuild_in_place() {
        val migrator = Migrator()
        migrator.refuseDestructiveChanges = true
        val writer = SqlText()
        migrator.writeUpdate(writer, RebuildableDelta())
        assertTrue(writer.toString().contains("rebuilt in place"))
    }

    @Test
    fun off_by_default() {
        assertFalse(Migrator().refuseDestructiveChanges)
        val writer = SqlText()
        Migrator().writeUpdate(writer, ReasonedDelta())
        assertTrue(writer.toString().contains("DROP TABLE"))
        assertTrue(writer.toString().contains("CREATE TABLE"))
    }

    /** The refusal names each stuck delta and its reason. */
    @Test
    fun the_refusal_message_carries_each_reason() {
        val message = assertThrows(SchemaMigrationException::class.java) {
            SchemaMigration(ReasonedDelta()).assertPatchingIsValid(AutoCreate.CREATE_OR_UPDATE)
        }.message!!
        assertTrue(message.contains("FakeDelta for things.documents"))
        assertTrue(message.contains("column 'amount' cannot be altered in place"))
    }
}
