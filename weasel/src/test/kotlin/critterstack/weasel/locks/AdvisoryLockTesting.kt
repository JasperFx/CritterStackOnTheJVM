package critterstack.weasel.locks

import critterstack.weasel.testing.Db
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** Weasel's `AdvisoryLockTesting`. Lock ids are in this area's own range, unique per call. */
object AdvisoryLockTesting {
    private val lastLockId = AtomicInteger(76_100_000)

    fun nextLockId(): Int = lastLockId.incrementAndGet()

    @JvmOverloads
    fun createLock(source: DataSource, transactional: Boolean, monitored: Boolean = false, releaseTimeout: Duration? = null): AdvisoryLock {
        val options = AdvisoryLockOptions()
        options.transactionalLockEnabled = transactional
        options.lockMonitoringEnabled = monitored
        if (releaseTimeout != null) options.releaseTimeout = releaseTimeout
        return AdvisoryLock(source, "localhost", options)
    }

    /** Whether a separate session could take the lock right now. The probe releases what it takes. */
    fun isFree(lockId: Int): Boolean = Db.connect().use { conn ->
        if (!AdvisoryLocks.tryGetGlobalLock(conn, lockId).succeeded) return false
        AdvisoryLocks.releaseGlobalLock(conn, lockId)
        true
    }

    /** The distinct backend pids holding any of the given advisory locks, in this database only. */
    fun backendsHolding(vararg lockIds: Int): List<Int> = Db.connect().use { conn ->
        conn.prepareStatement(
            "select distinct pid from pg_locks where locktype = 'advisory' and granted and objsubid = 1 and classid = 0 " +
                "and objid::bigint = any(?) and database = (select oid from pg_database where datname = current_database())",
        ).use { ps ->
            ps.setArray(1, conn.createArrayOf("bigint", lockIds.map { it.toLong() }.toTypedArray()))
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getInt(1)) } }
        }
    }

    /**
     * Drop the connections [theLock] holds [lockIds] on, the way a network failure would: Weasel terminates their
     * backends; this aborts them client side (no session but this test's own is touched), then waits until the server
     * has let go of the locks.
     */
    fun dropConnectionsHolding(theLock: AdvisoryLock, vararg lockIds: Int) {
        val connections: List<Connection> = theLock.connectionsHolding(*lockIds)
        check(connections.isNotEmpty()) { "Nothing holds those locks" }
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        for (c in connections) c.abort(executor)
        executor.shutdown()
        waitFor("the server never released the dropped connections' locks") { backendsHolding(*lockIds).isEmpty() }
    }

    fun waitFor(failureMessage: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            if (System.nanoTime() > deadline) throw TimeoutException(failureMessage)
            Thread.sleep(50)
        }
    }
}
