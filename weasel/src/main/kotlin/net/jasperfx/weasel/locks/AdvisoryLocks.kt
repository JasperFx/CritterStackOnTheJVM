package net.jasperfx.weasel.locks

import net.jasperfx.weasel.migrations.AttainLockResult
import net.jasperfx.weasel.migrations.GlobalLock
import java.sql.Connection
import java.sql.SQLException

/**
 * PostgreSQL advisory locks on a connection: Weasel's `AdvisoryLockExtensions`. Session locks (`pg_advisory_lock`) are
 * held until released or the session ends; transaction locks (`pg_advisory_xact_lock`) until the transaction ends, so
 * the connection must be in a transaction (autocommit off). The lock id is always a bound parameter.
 */
object AdvisoryLocks {
    /** Wait for the session lock: Weasel's `GetGlobalLock`. */
    @JvmStatic
    fun getGlobalLock(conn: Connection, lockId: Int) = execute(conn, "SELECT pg_advisory_lock(?)", lockId)

    /** Try for the session lock: Weasel's `TryGetGlobalLock`. A terminated session reads as "database not available". */
    @JvmStatic
    fun tryGetGlobalLock(conn: Connection, lockId: Int): AttainLockResult = tryLock(conn, "SELECT pg_try_advisory_lock(?)", lockId)

    /** Release the session lock: Weasel's `ReleaseGlobalLock`. */
    @JvmStatic
    fun releaseGlobalLock(conn: Connection, lockId: Int) = execute(conn, "SELECT pg_advisory_unlock(?)", lockId)

    /** Wait for the transaction lock: Weasel's `GetGlobalTxLock`. */
    @JvmStatic
    fun getGlobalTxLock(conn: Connection, lockId: Int) = execute(conn, "SELECT pg_advisory_xact_lock(?)", lockId)

    /** Try for the transaction lock: Weasel's `TryGetGlobalTxLock`. */
    @JvmStatic
    fun tryGetGlobalTxLock(conn: Connection, lockId: Int): AttainLockResult = tryLock(conn, "SELECT pg_try_advisory_xact_lock(?)", lockId)

    /** A [GlobalLock] on a session advisory lock: the lock a full apply takes (Marten's 4004 and the like). */
    @JvmStatic
    fun sessionGlobalLock(lockId: Int): GlobalLock = object : GlobalLock {
        override fun tryAttainLock(conn: Connection): AttainLockResult = tryGetGlobalLock(conn, lockId)
        override fun releaseLock(conn: Connection) = releaseGlobalLock(conn, lockId)
    }

    private fun execute(conn: Connection, sql: String, lockId: Int) {
        conn.prepareStatement(sql).use { ps ->
            ps.setInt(1, lockId)
            ps.execute()
        }
    }

    private fun tryLock(conn: Connection, sql: String, lockId: Int): AttainLockResult = try {
        conn.prepareStatement(sql).use { ps ->
            ps.setInt(1, lockId)
            ps.executeQuery().use { rs -> rs.next(); if (rs.getBoolean(1)) AttainLockResult.SUCCESS else AttainLockResult.failure() }
        }
    } catch (e: SQLException) {
        if (isDatabaseNotAvailable(e, conn)) AttainLockResult.failure(AttainLockResult.FailureReason.DATABASE_NOT_AVAILABLE) else throw e
    }

    /**
     * 57P01 admin_shutdown, as Weasel reads it, and also a session JDBC already knows is gone (class 08, or a closed
     * connection): pgJDBC reports a terminated backend as either.
     */
    internal fun isDatabaseNotAvailable(e: SQLException, conn: Connection): Boolean {
        val state = e.sqlState ?: ""
        return state == "57P01" || state.startsWith("08") || runCatching { conn.isClosed }.getOrDefault(true)
    }
}
