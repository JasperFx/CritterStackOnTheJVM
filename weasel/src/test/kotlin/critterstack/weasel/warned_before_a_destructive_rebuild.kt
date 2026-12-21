package critterstack.weasel

import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.MigrationLogger
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaMigrationException
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.TableDelta
import critterstack.weasel.tables.TestSchemas
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `warned_before_a_destructive_rebuild` (weasel#600), in the schema
 * `t6_destructive_rebuild`: a NOT NULL column with no default cannot be added to a table with rows, so the delta is
 * INVALID and [AutoCreate.ALL] drops and recreates the table, after a warning.
 */
class warned_before_a_destructive_rebuild {
    companion object {
        const val SCHEMA = "t6_destructive_rebuild"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    private class RecordingLogger : MigrationLogger {
        val warnings = ArrayList<String>()
        val statements = ArrayList<String>()
        override fun sqlExecuted(sql: String) { statements += sql }
        override fun destructiveChange(description: String) { warnings += description }
    }

    private fun arrangeRebuild(): SchemaMigration {
        TestSchemas.reset(SCHEMA)
        val initial = Table(DbObjectName(SCHEMA, "documents"))
        initial.addColumn("id", "integer").asPrimaryKey()
        Deltas.createInDatabase(initial)

        Db.exec("insert into t6_destructive_rebuild.documents (id) values (?)", 1)

        val changed = Table(DbObjectName(SCHEMA, "documents"))
        changed.addColumn("id", "integer").asPrimaryKey()
        changed.addColumn("name", "varchar").notNull()
        return Deltas.determine(changed)
    }

    private fun rowCount(): Long = Db.scalarLong("select count(*) from t6_destructive_rebuild.documents")

    @Test
    fun the_delta_says_why_it_cannot_be_applied_incrementally() {
        val migration = arrangeRebuild()
        assertEquals(SchemaPatchDifference.INVALID, migration.difference)
        assertEquals("column 'name' cannot be added to an existing table", migration.deltas.filterIsInstance<TableDelta>().single().invalidReason)
    }

    @Test
    fun warns_before_running_the_drop() {
        val migration = arrangeRebuild()
        val logger = RecordingLogger()
        Db.connect().use { PostgresqlMigrator().applyAll(it, migration, AutoCreate.ALL, logger) }

        val warning = logger.warnings.single()
        assertTrue(warning.contains("$SCHEMA.documents"))
        assertTrue(warning.contains("column 'name' cannot be added to an existing table"))
        assertTrue(warning.contains("any rows in it will be lost"))

        // Which they were: this is what the warning is for
        assertEquals(0L, rowCount())
    }

    @Test
    fun refuses_the_rebuild_when_the_migrator_is_told_to() {
        val migration = arrangeRebuild()
        val migrator = PostgresqlMigrator()
        migrator.refuseDestructiveChanges = true

        val ex = assertThrows(SchemaMigrationException::class.java) {
            Db.connect().use { migrator.applyAll(it, migration, AutoCreate.ALL, RecordingLogger()) }
        }
        assertTrue(ex.message!!.contains("column 'name' cannot be added to an existing table"))

        // And the row is still there, which is the whole point of the flag
        assertEquals(1L, rowCount())
    }
}
