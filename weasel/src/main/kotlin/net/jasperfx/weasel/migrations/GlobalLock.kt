package net.jasperfx.weasel.migrations

import java.sql.Connection

/** The outcome of trying for a lock: Weasel's `AttainLockResult`. */
class AttainLockResult private constructor(val succeeded: Boolean, val reason: FailureReason) {
    /** The database was not available (a terminated or broken session): reconnect and try again. */
    val shouldReconnect: Boolean get() = reason == FailureReason.DATABASE_NOT_AVAILABLE

    enum class FailureReason { NONE, FAILURE, DATABASE_NOT_AVAILABLE }

    override fun equals(other: Any?): Boolean = other is AttainLockResult && other.succeeded == succeeded && other.reason == reason
    override fun hashCode(): Int = 31 * succeeded.hashCode() + reason.hashCode()
    override fun toString(): String = if (succeeded) "AttainLockResult(Success)" else "AttainLockResult(Failure: $reason)"

    companion object {
        @JvmField
        val SUCCESS: AttainLockResult = AttainLockResult(true, FailureReason.NONE)

        @JvmStatic
        @JvmOverloads
        fun failure(reason: FailureReason = FailureReason.FAILURE): AttainLockResult = AttainLockResult(false, reason)
    }
}

/** The lock a full apply holds while it migrates, shared by every node: Weasel's `IGlobalLock<TConnection>`. */
interface GlobalLock {
    fun tryAttainLock(conn: Connection): AttainLockResult
    fun releaseLock(conn: Connection)
}

/** No lock at all: Weasel's `NulloGlobalList`. */
object NulloGlobalLock : GlobalLock {
    override fun tryAttainLock(conn: Connection): AttainLockResult = AttainLockResult.SUCCESS
    override fun releaseLock(conn: Connection) {}
}

/**
 * Reconnection when the database is unavailable while applying changes: Weasel's `ReconnectionOptions`. At most
 * [maxReconnectionCount] reconnections, the n-th after `n * delayInMs` milliseconds.
 */
data class ReconnectionOptions @JvmOverloads constructor(val maxReconnectionCount: Int = 3, val delayInMs: Int = 50) {
    companion object {
        @JvmField
        val DEFAULT: ReconnectionOptions = ReconnectionOptions()
    }
}

/**
 * A blocking attempt at the global migration lock did not get it (weasel#599): Weasel's
 * `GlobalLockUnavailableException`. An [IllegalStateException], as Weasel's is an `InvalidOperationException`.
 */
class GlobalLockUnavailableException @JvmOverloads constructor(
    message: String,
    cause: Throwable? = null,
    val resource: String? = null,
    val returnCode: Int? = null,
) : IllegalStateException(message, cause)

/** What a full apply does when it cannot attain the global lock (#308): JasperFx's `ResourceMigrationFailureMode`. */
enum class ResourceMigrationFailureMode {
    /** Throw, and abort startup. */
    FAIL_FAST,

    /** Return NONE and start against the schema the lock holder is applying. */
    CONTINUE_ON_FAILURES,
}
