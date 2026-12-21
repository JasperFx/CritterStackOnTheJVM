package critterstack.weasel.locks

import critterstack.weasel.migrations.M6
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.PrintWriter
import java.sql.Connection
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import javax.sql.DataSource

/** The fixed lock ids of Weasel's tests, moved into this area's range. */
private const val BASE = 76_000_000

/** Weasel.Postgresql.Tests `advisory_lock_usage`: [AdvisoryLocks] on plain connections. */
class advisory_lock_usage {
    private fun threeConnections(block: (Connection, Connection, Connection) -> Unit) =
        Db.connect().use { c1 -> Db.connect().use { c2 -> Db.connect().use { c3 -> block(c1, c2, c3) } } }

    @Test
    fun explicitly_release_global_session_locks() = threeConnections { conn1, conn2, _ ->
        AdvisoryLocks.getGlobalLock(conn1, BASE + 1)
        assertFalse(AdvisoryLocks.tryGetGlobalLock(conn2, BASE + 1).succeeded)
        AdvisoryLocks.releaseGlobalLock(conn1, BASE + 1)
        try {
            assertTrue(retry { AdvisoryLocks.tryGetGlobalLock(conn2, BASE + 1).succeeded }, "Advisory lock was not released")
        } finally {
            AdvisoryLocks.releaseGlobalLock(conn2, BASE + 1)
        }
    }

    @Test
    fun explicitly_release_global_tx_session_locks() = threeConnections { conn1, conn2, _ ->
        conn1.autoCommit = false
        conn2.autoCommit = false
        AdvisoryLocks.getGlobalTxLock(conn1, BASE + 2)
        assertFalse(AdvisoryLocks.tryGetGlobalTxLock(conn2, BASE + 2).succeeded)
        conn1.rollback()
        assertTrue(retry { AdvisoryLocks.tryGetGlobalTxLock(conn2, BASE + 2).succeeded }, "Advisory lock was not released")
        conn2.rollback()
    }

    @Test
    fun global_session_locks() = threeConnections { conn1, conn2, conn3 ->
        AdvisoryLocks.getGlobalLock(conn1, BASE + 24)
        try {
            assertFalse(AdvisoryLocks.tryGetGlobalLock(conn2, BASE + 24).succeeded)
            assertTrue(AdvisoryLocks.tryGetGlobalLock(conn3, BASE + 25).succeeded)
            assertFalse(AdvisoryLocks.tryGetGlobalLock(conn2, BASE + 25).succeeded)
        } finally {
            AdvisoryLocks.releaseGlobalLock(conn1, BASE + 24)
            AdvisoryLocks.releaseGlobalLock(conn3, BASE + 25)
        }
    }

    @Test
    fun tx_session_locks() = threeConnections { conn1, conn2, conn3 ->
        for (c in listOf(conn1, conn2, conn3)) c.autoCommit = false
        AdvisoryLocks.getGlobalTxLock(conn1, BASE + 4)
        assertFalse(AdvisoryLocks.tryGetGlobalTxLock(conn2, BASE + 4).succeeded)
        assertTrue(AdvisoryLocks.tryGetGlobalTxLock(conn3, BASE + 5).succeeded)
        assertFalse(AdvisoryLocks.tryGetGlobalTxLock(conn2, BASE + 5).succeeded)
        conn1.rollback(); conn2.rollback(); conn3.rollback()
    }

    private fun retry(attempt: () -> Boolean): Boolean {
        repeat(5) {
            if (attempt()) return true
            Thread.sleep(250)
        }
        return false
    }
}

/** Weasel.Postgresql.Tests `advisory_lock_usage.cs` (class `AdvisoryLockSpecs`). */
class AdvisoryLockSpecs {
    private lateinit var database: com.zaxxer.hikari.HikariDataSource
    private lateinit var theLock: AdvisoryLock

    @BeforeEach
    fun setUp() {
        database = M6.dataSource()
        theLock = AdvisoryLock(database, "localhost")
    }

    @AfterEach
    fun tearDown() {
        theLock.close()
        database.close()
    }

    @Test
    fun explicitly_release_global_session_locks() {
        Db.connect().use { conn2 ->
            assertTrue(theLock.tryAttainLock(BASE + 10))
            assertFalse(AdvisoryLocks.tryGetGlobalLock(conn2, BASE + 10).succeeded)
            theLock.releaseLock(BASE + 10)
            var released = false
            for (j in 0 until 5) {
                if (AdvisoryLocks.tryGetGlobalLock(conn2, BASE + 10).succeeded) { released = true; break }
                Thread.sleep(250)
            }
            assertTrue(released, "Advisory lock was not released")
            AdvisoryLocks.releaseGlobalLock(conn2, BASE + 10)
        }
    }
}

/**
 * Weasel.Postgresql.Tests `advisory_lock_usage.cs` (class `advisory_lock_disposal_guard`, weasel#349 / #353): a closed
 * data source ends the lock. Weasel's `ObjectDisposedException` is [DataSourceClosedException].
 */
class advisory_lock_disposal_guard {
    @Test
    fun throws_once_when_the_data_source_is_disposed_out_from_under_it() {
        val dataSource = M6.dataSource()
        val theLock = AdvisoryLock(dataSource, "localhost")
        dataSource.close()
        assertThrows<DataSourceClosedException> { theLock.tryAttainLock(BASE + 4242) }
        theLock.close()
    }

    /** The latch: after the first throw, a poll is answered without touching the pool (counted at the data source). */
    @Test
    fun latches_disposed_so_a_later_poll_never_touches_the_dead_pool() {
        val hikari = M6.dataSource()
        val dataSource = CountingDataSource(hikari)
        val theLock = AdvisoryLock(dataSource, "localhost")
        hikari.close()

        assertThrows<DataSourceClosedException> { theLock.tryAttainLock(BASE + 4244) }
        val opens = dataSource.opens.get()
        repeat(5) { assertFalse(theLock.tryAttainLock(BASE + 4244)) }
        assertEquals(opens, dataSource.opens.get())
        theLock.close()
    }

    @Test
    fun returns_false_once_the_lock_itself_has_begun_disposing() {
        M6.dataSource().use { dataSource ->
            val theLock = AdvisoryLock(dataSource, "localhost")
            theLock.close()
            assertFalse(theLock.tryAttainLock(BASE + 4243))
        }
    }

    private class CountingDataSource(private val inner: DataSource) : DataSource by inner {
        val opens = AtomicInteger()
        override fun getConnection(): Connection { opens.incrementAndGet(); return inner.connection }
        override fun getConnection(username: String?, password: String?): Connection { opens.incrementAndGet(); return inner.getConnection(username, password) }
        override fun <T : Any?> unwrap(iface: Class<T>): T = if (iface.isInstance(this)) iface.cast(this) else inner.unwrap(iface)
        override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this) || inner.isWrapperFor(iface)
        override fun getLogWriter(): PrintWriter? = inner.logWriter
        override fun getParentLogger(): Logger = inner.parentLogger
    }
}

/** Weasel.Postgresql.Tests `advisory_lock_usage.cs` (class `advisory_lock_dispose_race`, weasel#396). */
class advisory_lock_dispose_race {
    private val theLockId = BASE + 3_960_001

    private fun options(transactional: Boolean) = AdvisoryLockOptions().apply { transactionalLockEnabled = transactional }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun an_acquire_that_completes_after_disposal_does_not_strand_its_lock(transactional: Boolean) {
        val lockId = if (transactional) theLockId else theLockId + 10
        M6.dataSource().use { source ->
            repeat(20) {
                val racedLock = AdvisoryLock(source, "localhost", options(transactional))
                val attain = Thread.ofVirtual().start { runCatching { racedLock.tryAttainLock(lockId) } }
                racedLock.close()
                attain.join()
            }
            M6.dataSource().use { otherSource ->
                AdvisoryLock(otherSource, "localhost", options(transactional)).use { successor ->
                    assertTrue(successor.tryAttainLock(lockId), "a closed AdvisoryLock stranded the handle it acquired mid-close")
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun disposal_releases_a_lock_attained_before_it(transactional: Boolean) {
        val lockId = if (transactional) theLockId + 1 else theLockId + 11
        M6.dataSource().use { source ->
            val theLock = AdvisoryLock(source, "localhost", options(transactional))
            assertTrue(theLock.tryAttainLock(lockId))
            assertTrue(theLock.hasLock(lockId))
            theLock.close()
            assertFalse(theLock.hasLock(lockId))
            M6.dataSource().use { otherSource ->
                AdvisoryLock(otherSource, "localhost", options(transactional)).use { successor ->
                    assertTrue(successor.tryAttainLock(lockId))
                }
            }
        }
    }
}
