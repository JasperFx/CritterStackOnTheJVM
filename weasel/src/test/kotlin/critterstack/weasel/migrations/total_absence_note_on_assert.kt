package critterstack.weasel.migrations

import critterstack.weasel.schema.AutoCreate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Weasel.Postgresql.Tests `total_absence_note_on_assert` (weasel#598). */
class total_absence_note_on_assert {
    private val schemaName = "m6_total_absence"
    private val theDataSource = M6.dataSource()

    @BeforeEach
    fun setUp() = M6.resetSchema(schemaName)

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        M6.dropSchema(schemaName)
    }

    @Test
    fun says_so_when_every_configured_object_is_missing() {
        val db = DatabaseWithTables("total_absence", theDataSource, AutoCreate.NONE, ownsDataSource = false)
        db.addTable(table(schemaName, "one", "id" to "integer"))
        db.addTable(table(schemaName, "two", "id" to "integer"))

        val exception = assertThrows<DatabaseValidationException> { db.assertDatabaseMatchesConfiguration() }
        assertTrue(exception.message!!.contains("all 2 of the configured objects are reported as missing"))
        assertTrue(exception.message!!.contains("privileges"))
        assertTrue(exception.message!!.contains("CREATE TABLE"))
    }

    @Test
    fun stays_quiet_when_only_some_of_the_configuration_is_missing() {
        val applied = DatabaseWithTables("total_absence", theDataSource, AutoCreate.ALL, ownsDataSource = false)
        applied.addTable(table(schemaName, "one", "id" to "integer"))
        applied.applyAllConfiguredChangesToDatabase()

        val db = DatabaseWithTables("total_absence", theDataSource, AutoCreate.NONE, ownsDataSource = false)
        db.addTable(table(schemaName, "one", "id" to "integer"))
        db.addTable(table(schemaName, "two", "id" to "integer"))

        val exception = assertThrows<DatabaseValidationException> { db.assertDatabaseMatchesConfiguration() }
        assertFalse(exception.message!!.contains("reported as missing"))
    }
}

/** Weasel.Postgresql.Tests `assert_reports_unappliable_drift_as_validation_failure` (weasel#601). */
class assert_reports_unappliable_drift_as_validation_failure {
    private val schemaName = "m6_assert_unappliable"
    private val theDataSource = M6.dataSource()

    @BeforeEach
    fun setUp() = M6.resetSchema(schemaName)

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        M6.dropSchema(schemaName)
    }

    /**
     * Adding a NOT NULL column with no default to an existing table cannot be done with ALTER TABLE, so the delta is
     * INVALID and there is no rebuild for it on PostgreSQL.
     */
    private fun arrangeUnappliableDrift(): DatabaseWithTables {
        val applied = DatabaseWithTables("assert_unappliable", theDataSource, AutoCreate.ALL, ownsDataSource = false)
        applied.addTable(table(schemaName, "documents", "id" to "integer"))
        applied.applyAllConfiguredChangesToDatabase()

        val changed = table(schemaName, "documents", "id" to "integer")
        changed.addColumn("name", "varchar").notNull()
        val db = DatabaseWithTables("assert_unappliable", theDataSource, AutoCreate.NONE, ownsDataSource = false)
        db.addTable(changed)
        return db
    }

    @Test
    fun throws_a_validation_exception_rather_than_a_migration_exception() {
        val db = arrangeUnappliableDrift()
        org.junit.jupiter.api.Assertions.assertEquals(critterstack.weasel.schema.SchemaPatchDifference.INVALID, db.createMigration().difference)
        assertThrows<DatabaseValidationException> { db.assertDatabaseMatchesConfiguration() }
    }

    @Test
    fun says_that_the_drift_cannot_be_applied_incrementally_and_keeps_the_refusal() {
        val db = arrangeUnappliableDrift()
        val ex = assertThrows<DatabaseValidationException> { db.assertDatabaseMatchesConfiguration() }
        assertTrue(ex.message!!.contains("cannot be applied incrementally"))
        assertTrue(ex.cause is critterstack.weasel.schema.SchemaMigrationException)
        assertTrue(ex.message!!.contains("DROP TABLE"))
    }

    @Test
    fun ordinary_drift_still_reads_exactly_as_it_did() {
        val db = DatabaseWithTables("assert_unappliable", theDataSource, AutoCreate.NONE, ownsDataSource = false)
        db.addTable(table(schemaName, "documents", "id" to "integer"))
        val ex = assertThrows<DatabaseValidationException> { db.assertDatabaseMatchesConfiguration() }
        assertTrue(ex.message!!.contains("These changes detected:"))
        assertFalse(ex.message!!.contains("cannot be applied incrementally"))
        org.junit.jupiter.api.Assertions.assertNull(ex.cause)
    }
}

/** Weasel.Postgresql.Tests `Bug983_AutoCreateNoneStillValidatesSchema`. */
class Bug983_AutoCreateNoneStillValidatesSchema {
    private val schemaName = "m6_bug983"
    private val theDataSource = M6.dataSource()

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        M6.dropSchema(schemaName)
    }

    @Test
    fun assert_throws_when_table_is_missing_even_with_autocreate_none() {
        M6.resetSchema(schemaName)
        val db = DatabaseWithTables("bug983", theDataSource, AutoCreate.NONE, ownsDataSource = false)
        db.addTable(table(schemaName, "documents", "id" to "integer"))
        assertThrows<DatabaseValidationException> { db.assertDatabaseMatchesConfiguration() }
    }
}
