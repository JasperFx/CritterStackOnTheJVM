package critterstack.weasel.locks

import com.zaxxer.hikari.HikariDataSource
import java.sql.SQLException
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource

/** How an [AdvisoryLock] holds its locks: Weasel's `AdvisoryLockOptions`. */
class AdvisoryLockOptions {
    /** Watch each holding connection, so [AdvisoryLock.hasLock] notices a lock lost with its connection. */
    var lockMonitoringEnabled: Boolean = false

    /** Transaction-scoped locks, one dedicated connection each, instead of session locks multiplexed onto shared ones. */
    var transactionalLockEnabled: Boolean = false

    /** How long [AdvisoryLock.close] waits for its releases (weasel#676). Zero or negative waits for all of them. */
    var releaseTimeout: Duration = Duration.ofSeconds(5)
}

/** Who holds an advisory lock in this database: Weasel's `AdvisoryLockHolder`. */
data class AdvisoryLockHolder(
    val lockId: Int,
    /** The backend pid. */
    val sessionId: String?,
    val applicationName: String?,
    val clientAddress: String?,
    val heldSince: OffsetDateTime?,
    /** Whether the asking [AdvisoryLock] is the holder. */
    val isCurrentNode: Boolean,
)

/** The data source an [AdvisoryLock] uses has been closed: Weasel's `ObjectDisposedException` from a disposed pool. */
class DataSourceClosedException(message: String, cause: Throwable?) : IllegalStateException(message, cause)

/**
 * The advisory locks a node holds for leadership (the async daemon's shards, the projection coordinator): Weasel's
 * `AdvisoryLock` (JasperFx's `IAdvisoryLock`), which takes the locks itself since weasel#908.
 *
 * - Session locks (the default) are multiplexed onto shared connections. Advisory session locks are reentrant within
 *   a session, so a second attempt at a lock id this node holds, or one by another node sharing the data source, runs
 *   on a different connection and is excluded like any other session.
 * - Transactional locks each get a dedicated connection with an open transaction.
 * - A closed data source ends the lock: the first attempt throws [DataSourceClosedException] and latches the lock
 *   closed, and every later attempt answers false without touching the pool (weasel#349 / weasel#353).
 * - An attempt that completes after [close] began releases what it took (weasel#396).
 *
 * Weasel resolves a multi-host `NpgsqlDataSource` to its primary; on the JVM that is the data source's own
 * `targetServerType=primary`.
 */
class AdvisoryLock @JvmOverloads constructor(
    private val dataSource: DataSource,
    private val databaseName: String,
    private val options: AdvisoryLockOptions = AdvisoryLockOptions(),
    private val logger: System.Logger = System.getLogger(AdvisoryLock::class.java.name),
) : AutoCloseable {
    private val handlesLock = Any()
    private val handles = HashMap<Int, AdvisoryLockConnection>()
    private val sessionConnections = ArrayList<AdvisoryLockConnection>()
    private var disposed = false

    private val isDisposed: Boolean get() = synchronized(handlesLock) { disposed }

    /** Whether this node holds [lockId]; with monitoring, false once the holding connection is lost. */
    fun hasLock(lockId: Int): Boolean {
        val connection = synchronized(handlesLock) { handles[lockId] } ?: return false
        return if (options.lockMonitoringEnabled) !connection.isLost else true
    }

    /** Try for [lockId] without waiting. False when another session holds it, or this lock is closed. */
    fun tryAttainLock(lockId: Int): Boolean {
        if (isDisposed) return false
        try {
            return if (options.transactionalLockEnabled) tryAttainTransactionalLock(lockId) else tryAttainSessionLock(lockId)
        } catch (e: Exception) {
            if (e is DataSourceClosedException) throw e
            if (isDataSourceClosed()) {
                synchronized(handlesLock) { disposed = true }
                throw DataSourceClosedException("The data source of the advisory lock for database $databaseName has been closed", e)
            }
            if (isDisposed && (e is SQLException || e is IllegalStateException)) return false
            throw e
        }
    }

    private fun isDataSourceClosed(): Boolean =
        runCatching { dataSource.unwrap(HikariDataSource::class.java) }.getOrNull()?.isClosed ?: false

    private fun tryAttainTransactionalLock(lockId: Int): Boolean {
        val connection = AdvisoryLockConnection.open(dataSource, true)
        val attained = try {
            connection.tryLock(lockId.toLong())
        } catch (e: Exception) {
            connection.close()
            throw e
        }
        if (!attained) {
            connection.close()
            return false
        }

        var orphaned: AdvisoryLockConnection? = null
        var replaced: AdvisoryLockConnection? = null
        synchronized(handlesLock) {
            if (disposed) orphaned = connection
            else {
                replaced = handles.remove(lockId)
                handles[lockId] = connection
            }
        }
        orphaned?.let { closeSafely(it); return false }
        replaced?.let { closeSafely(it) }
        if (options.lockMonitoringEnabled) connection.startMonitoring()
        return true
    }

    private fun tryAttainSessionLock(lockId: Int): Boolean {
        var attempt = 0
        while (true) {
            val connection = claimSessionConnection(lockId) ?: return false
            val attained = try {
                connection.tryLock(lockId.toLong())
            } catch (e: Exception) {
                unclaimSessionConnection(connection)
                // A connection lost since it was last used: try once more on another
                if (connection.isLost && attempt == 0 && !isDisposed) {
                    attempt++
                    continue
                }
                throw e
            }

            if (!attained) {
                unclaimSessionConnection(connection)
                return false
            }

            var stored = false
            var duplicate = false
            var replaced: AdvisoryLockConnection? = null
            synchronized(handlesLock) {
                val existing = handles[lockId]
                if (disposed) {
                    // close() has drained the handles: release what this attempt took
                } else if (existing === connection) {
                    duplicate = true
                } else {
                    if (existing != null) {
                        handles.remove(lockId)
                        existing.held--
                        existing.users++
                        replaced = existing
                    }
                    handles[lockId] = connection
                    connection.held++
                    stored = true
                }
            }

            if (!stored) unlockSafely(connection, lockId)
            unclaimSessionConnection(connection)
            replaced?.let { releaseSessionLock(it, lockId, rethrow = false) }
            if (stored && options.lockMonitoringEnabled) connection.startMonitoring()
            return stored && !duplicate
        }
    }

    /** A shared connection that does not already hold [lockId] (so the attempt is not reentrant), or a new one. */
    private fun claimSessionConnection(lockId: Int): AdvisoryLockConnection? {
        synchronized(handlesLock) {
            if (disposed) return null
            val holder = handles[lockId]
            for (candidate in sessionConnections) {
                if (candidate.isLost || candidate.closing || candidate === holder) continue
                candidate.users++
                return candidate
            }
        }

        val connection = AdvisoryLockConnection.open(dataSource, false)
        synchronized(handlesLock) {
            if (!disposed) {
                connection.users++
                sessionConnections += connection
                return connection
            }
        }
        connection.close()
        return null
    }

    private fun unclaimSessionConnection(connection: AdvisoryLockConnection) {
        synchronized(handlesLock) { connection.users-- }
        closeSessionConnectionIfIdle(connection)
    }

    private fun closeSessionConnectionIfIdle(connection: AdvisoryLockConnection) {
        synchronized(handlesLock) {
            if (connection.closing || connection.users > 0) return
            if (connection.held > 0 && !connection.isLost) return
            connection.closing = true
            sessionConnections.remove(connection)
        }
        closeSafely(connection)
    }

    /**
     * Who holds [lockId] in this database (pg_locks joined to pg_stat_activity), or null: Weasel's `FindHolderAsync`.
     * A lock id is a bigint key: classid holds the high 32 bits, objid the low 32, both unsigned.
     */
    fun findHolder(lockId: Int): AdvisoryLockHolder? {
        val key = lockId.toLong()
        val classId = (key ushr 32) and 0xFFFFFFFFL
        val objId = key and 0xFFFFFFFFL
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                SELECT l.pid, a.application_name, a.client_addr::text, a.backend_start
                FROM pg_locks l
                LEFT JOIN pg_stat_activity a ON a.pid = l.pid
                WHERE l.locktype = 'advisory'
                  AND l.database = (SELECT oid FROM pg_database WHERE datname = current_database())
                  AND l.classid::bigint = ?
                  AND l.objid::bigint = ?
                  AND l.granted
                LIMIT 1
                """.trimIndent(),
            ).use { ps ->
                ps.setLong(1, classId)
                ps.setLong(2, objId)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    val pid = rs.getInt(1).takeUnless { rs.wasNull() }
                    return AdvisoryLockHolder(
                        lockId = lockId,
                        sessionId = pid?.toString(),
                        applicationName = rs.getString(2),
                        clientAddress = rs.getString(3),
                        heldSince = rs.getObject(4, OffsetDateTime::class.java),
                        isCurrentNode = hasLock(lockId),
                    )
                }
            }
        }
    }

    /** Release [lockId] if this node holds it; a no-op otherwise, and quiet for a lock lost with its connection. */
    fun releaseLock(lockId: Int) {
        val connection: AdvisoryLockConnection
        synchronized(handlesLock) {
            connection = handles.remove(lockId) ?: return
            if (!connection.isTransactional) {
                connection.held--
                connection.users++
            }
        }
        if (connection.isTransactional) connection.close() else releaseSessionLock(connection, lockId, rethrow = true)
    }

    private fun releaseSessionLock(connection: AdvisoryLockConnection, lockId: Int, rethrow: Boolean) {
        try {
            if (rethrow) unlock(connection, lockId) else unlockSafely(connection, lockId)
        } finally {
            unclaimSessionConnection(connection)
        }
    }

    private fun unlock(connection: AdvisoryLockConnection, lockId: Int) {
        if (connection.isLost) return
        try {
            connection.unlock(lockId.toLong())
        } catch (e: Exception) {
            if (!connection.isLost) throw e
            // The server released it with the connection
        }
    }

    private fun unlockSafely(connection: AdvisoryLockConnection, lockId: Int) {
        try {
            unlock(connection, lockId)
        } catch (_: IllegalStateException) {
            // Disposed under us
        } catch (e: Exception) {
            logger.log(System.Logger.Level.ERROR, "Error trying to release advisory lock $lockId for database $databaseName", e)
        }
    }

    /**
     * Release every held lock, concurrently, waiting at most [AdvisoryLockOptions.releaseTimeout] (weasel#676), and
     * refuse any later attempt. Releases still running past the timeout finish on their own, and are logged.
     */
    override fun close() {
        val releases: List<Pair<AdvisoryLockConnection, List<Int>>>
        val idle: List<AdvisoryLockConnection>
        synchronized(handlesLock) {
            disposed = true
            releases = handles.entries.groupBy({ it.value }, { it.key }).map { it.key to it.value }
            handles.clear()
            idle = sessionConnections.filter { it.users == 0 && it.held == 0 }
            for ((connection, _) in releases) {
                connection.held = 0
                if (!connection.isTransactional) connection.users++
            }
        }

        for (connection in idle) closeSessionConnectionIfIdle(connection)

        val total = releases.sumOf { it.second.size }
        if (total == 0) return

        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val tasks = releases.map { (connection, lockIds) -> CompletableFuture.runAsync({ releaseOnDisposal(connection, lockIds) }, executor) }
        executor.shutdown()
        val all = CompletableFuture.allOf(*tasks.toTypedArray())

        val timeout = options.releaseTimeout
        if (timeout.isZero || timeout.isNegative) {
            all.join()
            return
        }

        try {
            all.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            val outstanding = tasks.indices.filter { !tasks[it].isDone }.sumOf { releases[it].second.size }
            logger.log(
                System.Logger.Level.WARNING,
                "Timed out after $timeout waiting to release $outstanding of $total advisory locks for database $databaseName. " +
                    "The releases are still running and the locks will be released when they complete, but leadership of " +
                    "those locks cannot move to another node until then. See https://github.com/JasperFx/weasel/issues/676",
            )
        }
    }

    private fun releaseOnDisposal(connection: AdvisoryLockConnection, lockIds: List<Int>) {
        if (connection.isTransactional) {
            closeSafely(connection)
            return
        }
        try {
            for (lockId in lockIds) unlockSafely(connection, lockId)
        } finally {
            unclaimSessionConnection(connection)
        }
    }

    private fun closeSafely(connection: AdvisoryLockConnection) {
        try {
            connection.close()
        } catch (e: Exception) {
            logger.log(System.Logger.Level.ERROR, "Error trying to dispose of advisory locks for database $databaseName", e)
        }
    }

    /** For tests: the JDBC connections holding [lockIds], so a test can drop them the way a network failure would. */
    internal fun connectionsHolding(vararg lockIds: Int): List<java.sql.Connection> =
        synchronized(handlesLock) { lockIds.toList().mapNotNull { id -> handles[id]?.jdbcConnection }.distinct() }
}
