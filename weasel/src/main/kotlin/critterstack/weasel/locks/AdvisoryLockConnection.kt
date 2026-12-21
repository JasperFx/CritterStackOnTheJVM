package critterstack.weasel.locks

import java.sql.Connection
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.sql.DataSource
import kotlin.concurrent.withLock

/**
 * One connection holding advisory locks for an [AdvisoryLock]: Weasel's `AdvisoryLockConnection`. Session locks are
 * multiplexed onto it; a transactional one holds one `pg_advisory_xact_lock` in its open transaction.
 *
 * The monitor (when on) probes the connection with `isValid` every [MONITOR_PERIOD] and marks it lost when the probe
 * fails. Weasel parks the connection in Npgsql's `WaitAsync`, which notices a dropped socket at once; JDBC has no such
 * wait, so a lost connection is noticed within one period instead. The probe takes the gate only with `tryLock`, so it
 * never holds up a lock or an unlock for more than one round trip (weasel#676), and nothing ever interrupts a thread
 * doing socket I/O (on a virtual thread, that would close the socket).
 */
internal class AdvisoryLockConnection private constructor(
    private val connection: Connection,
    val isTransactional: Boolean,
) : AutoCloseable {
    private val gate = ReentrantLock()
    private val stop = CountDownLatch(1)
    private val monitorLock = Any()
    private var monitor: Thread? = null

    @Volatile private var lost = false
    @Volatile private var disposed = false

    // Guarded by AdvisoryLock's handles lock
    var held = 0
    var users = 0
    var closing = false

    val isLost: Boolean get() = lost

    /** For tests: the JDBC connection, so a test can drop it the way a network failure would. */
    internal val jdbcConnection: Connection get() = connection

    fun tryLock(key: Long): Boolean = use {
        val sql = if (isTransactional) "SELECT pg_catalog.pg_try_advisory_xact_lock(?)" else "SELECT pg_catalog.pg_try_advisory_lock(?)"
        connection.prepareStatement(sql).use { ps ->
            ps.setLong(1, key)
            ps.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
    }

    fun unlock(key: Long) {
        use {
            connection.prepareStatement("SELECT pg_catalog.pg_advisory_unlock(?)").use { ps ->
                ps.setLong(1, key)
                ps.executeQuery().close()
            }
        }
    }

    fun startMonitoring() {
        synchronized(monitorLock) {
            if (disposed || monitor != null) return
            monitor = Thread.ofVirtual().name("advisory-lock-monitor").start { monitorLoop() }
        }
    }

    private fun monitorLoop() {
        while (!disposed && !lost) {
            if (stop.await(MONITOR_PERIOD.toMillis(), TimeUnit.MILLISECONDS)) return
            if (!gate.tryLock()) continue
            try {
                if (disposed) return
                if (!connection.isValid(PROBE_TIMEOUT_SECONDS)) markLost()
            } catch (_: Exception) {
                if (isBroken()) markLost()
            } finally {
                gate.unlock()
            }
        }
    }

    private fun <T> use(operation: () -> T): T {
        check(!disposed) { "The advisory lock connection has been disposed" }
        gate.withLock {
            try {
                return operation()
            } catch (e: Exception) {
                if (isBroken()) markLost()
                throw e
            }
        }
    }

    /**
     * Stop the monitor, then give up everything held: roll back a transactional connection, or `pg_advisory_unlock_all`
     * a session one, and close it. A connection already lost is just closed.
     */
    override fun close() {
        val running: Thread?
        synchronized(monitorLock) {
            if (disposed) return
            disposed = true
            running = monitor
        }
        stop.countDown()
        running?.join(Duration.ofSeconds(PROBE_TIMEOUT_SECONDS + 1L))

        gate.withLock {
            try {
                if (!lost) {
                    if (isTransactional) connection.rollback()
                    else connection.createStatement().use { it.execute("SELECT pg_catalog.pg_advisory_unlock_all()") }
                }
            } catch (_: Exception) {
                markLost()
            } finally {
                runCatching { connection.close() }
                markLost()
            }
        }
    }

    private fun isBroken(): Boolean = try {
        connection.isClosed || !connection.isValid(PROBE_TIMEOUT_SECONDS)
    } catch (_: Exception) {
        true
    }

    private fun markLost() {
        lost = true
    }

    companion object {
        private val MONITOR_PERIOD: Duration = Duration.ofMillis(500)
        private const val PROBE_TIMEOUT_SECONDS = 2

        fun open(dataSource: DataSource, transactional: Boolean): AdvisoryLockConnection {
            val connection = dataSource.connection
            try {
                if (transactional) connection.autoCommit = false
                return AdvisoryLockConnection(connection, transactional)
            } catch (e: Exception) {
                runCatching { connection.close() }
                throw e
            }
        }
    }
}
