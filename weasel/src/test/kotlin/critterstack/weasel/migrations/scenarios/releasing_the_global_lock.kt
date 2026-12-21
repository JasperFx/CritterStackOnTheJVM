package critterstack.weasel.migrations.scenarios

import com.zaxxer.hikari.HikariDataSource
import critterstack.weasel.locks.AdvisoryLockTesting
import critterstack.weasel.locks.AdvisoryLocks
import critterstack.weasel.migrations.AttainLockResult
import critterstack.weasel.migrations.GlobalLock
import critterstack.weasel.migrations.M6
import critterstack.weasel.migrations.TestDatabaseWithTables
import critterstack.weasel.schema.AutoCreate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import java.sql.Connection

/** Weasel.Postgresql.Tests `Migrations/releasing_the_global_lock` (weasel#659). */
class releasing_the_global_lock {
    private val schemaName = "m6_global_lock"
    private lateinit var theDataSource: HikariDataSource
    private lateinit var theDatabase: TestDatabaseWithTables
    private val theLock = CountingGlobalLock(AdvisoryLockTesting.nextLockId())

    @BeforeEach
    fun setUp() {
        M6.resetSchema(schemaName)
        theDataSource = M6.dataSource()
        theDatabase = TestDatabaseWithTables(AutoCreate.ALL, "Migrations", theDataSource)
    }

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        M6.dropSchema(schemaName)
    }

    /** A table whose DDL the server refuses, so the apply throws after the lock was attained. */
    private fun configureAMigrationThatWillFail() {
        theDatabase.feature("One").addTable(schemaName, "one").addColumn("bad", "this_type_does_not_exist")
    }

    @Test
    fun the_lock_is_released_after_a_successful_apply() {
        theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase(theLock)
        assertEquals(1, theLock.attained)
        assertEquals(1, theLock.released)
    }

    @Test
    fun the_lock_is_released_after_a_failed_apply() {
        configureAMigrationThatWillFail()
        assertThrows<PSQLException> { theDatabase.applyAllConfiguredChangesToDatabase(theLock) }
        assertEquals(1, theLock.attained)
        assertEquals(1, theLock.released)
    }

    @Test
    fun another_node_can_attain_the_lock_after_a_failed_apply() {
        configureAMigrationThatWillFail()
        assertThrows<PSQLException> { theDatabase.applyAllConfiguredChangesToDatabase(theLock) }
        assertTrue(AdvisoryLockTesting.isFree(theLock.lockId))
    }

    @Test
    fun a_release_that_fails_does_not_replace_the_migration_failure() {
        theLock.releaseThrows = true
        configureAMigrationThatWillFail()
        assertThrows<PSQLException> { theDatabase.applyAllConfiguredChangesToDatabase(theLock) }
    }
}

/** A real session advisory lock on a lock id of its own, counting what the caller does with it. */
class CountingGlobalLock(val lockId: Int) : GlobalLock {
    var attained = 0
        private set
    var released = 0
        private set
    var releaseThrows = false

    override fun tryAttainLock(conn: Connection): AttainLockResult {
        val result = AdvisoryLocks.tryGetGlobalLock(conn, lockId)
        if (result.succeeded) attained++
        return result
    }

    override fun releaseLock(conn: Connection) {
        released++
        if (releaseThrows) throw IllegalStateException("the lock could not be released")
        AdvisoryLocks.releaseGlobalLock(conn, lockId)
    }
}
