package critterstack.weasel.migrations.scenarios

import com.zaxxer.hikari.HikariDataSource
import critterstack.weasel.locks.AdvisoryLocks
import critterstack.weasel.migrations.AttainLockResult
import critterstack.weasel.migrations.GlobalLock
import critterstack.weasel.migrations.M6
import critterstack.weasel.migrations.ReconnectionOptions
import critterstack.weasel.migrations.ResourceMigrationFailureMode
import critterstack.weasel.migrations.TestDatabaseWithTables
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.SchemaMigrationException
import critterstack.weasel.schema.SchemaPatchDifference
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection

/**
 * Weasel.Postgresql.Tests `Migrations/migration_scenario_tests.cs` (class `SchemaMigrationTests`). The database being
 * unavailable is simulated in-process: [FlakyConnectionGlobalLock] reports it once instead of terminating its own
 * backend, and the abandoned connection is checked for being closed.
 */
class SchemaMigrationTests {
    private val schemaName = "m6_migrations"
    private lateinit var theDataSource: HikariDataSource
    private lateinit var theDatabase: TestDatabaseWithTables

    @BeforeEach
    fun setUp() {
        M6.resetSchema(schemaName)
        theDataSource = M6.dataSource()
        theDatabase = TestDatabaseWithTables(AutoCreate.NONE, "Migrations", theDataSource)
    }

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        M6.dropSchema(schemaName)
    }

    @Test
    fun calling_apply_will_override_AutoCreate_none() {
        assertEquals(AutoCreate.NONE, theDatabase.autoCreate)
        theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase()
        theDatabase.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun assert_valid_change_with_only_creation_deltas() {
        theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase()
        theDatabase.feature("One").addTable(schemaName, "two")

        val migration = theDatabase.createMigration()
        assertEquals(SchemaPatchDifference.CREATE, migration.difference)
        migration.assertPatchingIsValid(AutoCreate.ALL)
        migration.assertPatchingIsValid(AutoCreate.NONE)
        migration.assertPatchingIsValid(AutoCreate.CREATE_ONLY)
        migration.assertPatchingIsValid(AutoCreate.CREATE_OR_UPDATE)
    }

    @Test
    fun assert_valid_change_with_an_update_deltas() {
        val table = theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase()
        table.addColumn("description", "varchar")

        val migration = theDatabase.createMigration()
        assertEquals(SchemaPatchDifference.UPDATE, migration.difference)
        migration.assertPatchingIsValid(AutoCreate.ALL)
        migration.assertPatchingIsValid(AutoCreate.NONE)
        migration.assertPatchingIsValid(AutoCreate.CREATE_OR_UPDATE)
        assertThrows<SchemaMigrationException> { migration.assertPatchingIsValid(AutoCreate.CREATE_ONLY) }
    }

    @Test
    fun assert_reconnection_succeeds_on_database_not_available_once_with_default_retries() {
        val connectionGlobalLock = FlakyConnectionGlobalLock()
        theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase(connectionGlobalLock)
        assertTrue(connectionGlobalLock.failed)
        assertTrue(connectionGlobalLock.retried)
    }

    /** weasel#664: the connection the reconnection loop walks away from is closed, not left for a finalizer. */
    @Test
    fun reconnecting_disposes_the_connection_it_abandons() {
        val connectionGlobalLock = FlakyConnectionGlobalLock()
        theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase(connectionGlobalLock)

        assertTrue(connectionGlobalLock.retried)
        assertEquals(2, connectionGlobalLock.connectionsSeen.size)
        val abandoned = connectionGlobalLock.connectionsSeen[0]
        assertNotSame(abandoned, connectionGlobalLock.connectionsSeen[1])
        assertTrue(abandoned.isClosed)
    }

    @Test
    fun assert_fails_with_InvalidOperationException_on_database_not_available_with_no_retries() {
        val connectionGlobalLock = FlakyConnectionGlobalLock()
        theDatabase.feature("One").addTable(schemaName, "one")

        val exception = assertThrows<IllegalStateException> {
            theDatabase.applyAllConfiguredChangesToDatabase(connectionGlobalLock, null, ReconnectionOptions(0))
        }
        assertTrue(exception.message!!.startsWith("Unable to attain the global lock in time to apply database changes."))
        assertTrue(exception.message!!.contains("ContinueOnFailures"))
        assertTrue(connectionGlobalLock.failed)
        assertFalse(connectionGlobalLock.retried)
    }

    @Test
    fun continue_on_failures_returns_None_instead_of_throwing_when_lock_not_attained() {
        theDatabase.resourceMigrationFailureMode = ResourceMigrationFailureMode.CONTINUE_ON_FAILURES
        val connectionGlobalLock = FlakyConnectionGlobalLock()
        theDatabase.feature("One").addTable(schemaName, "one")

        val difference = theDatabase.applyAllConfiguredChangesToDatabase(connectionGlobalLock, null, ReconnectionOptions(0))
        assertEquals(SchemaPatchDifference.NONE, difference)
        assertTrue(connectionGlobalLock.failed)
    }
}

/**
 * Weasel's `FlakyConnectionGlobalLock`: the first attempt reports the database unavailable (Weasel terminates its own
 * backend to get there; this reports it in-process), every later one takes a real session advisory lock.
 */
class FlakyConnectionGlobalLock : GlobalLock {
    var retried = false
        private set
    var failed = false
        private set
    val connectionsSeen = ArrayList<Connection>()

    override fun tryAttainLock(conn: Connection): AttainLockResult {
        connectionsSeen += conn
        if (!failed) {
            failed = true
            return AttainLockResult.failure(AttainLockResult.FailureReason.DATABASE_NOT_AVAILABLE)
        }
        retried = true
        return AdvisoryLocks.tryGetGlobalLock(conn, APPLY_CHANGES_LOCK_ID)
    }

    override fun releaseLock(conn: Connection) = AdvisoryLocks.releaseGlobalLock(conn, APPLY_CHANGES_LOCK_ID)

    private companion object {
        /** Weasel's 4004, moved into this area's own range. */
        const val APPLY_CHANGES_LOCK_ID = 76_004_004
    }
}
