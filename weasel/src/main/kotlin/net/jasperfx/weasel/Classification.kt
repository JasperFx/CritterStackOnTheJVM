package net.jasperfx.weasel

import net.jasperfx.ConcurrencyException
import org.postgresql.util.PSQLException
import java.io.IOException
import java.sql.BatchUpdateException
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

/** What a failed write attempt is known to have left behind (baseline §4.4, jvm_options §3). */
enum class Outcome {
    /** The attempt never sent anything: Hikari refused a connection from getConnection(). */
    NotStarted,
    /** The server rolled the transaction back and said so, with an allowlisted SQLSTATE. */
    RolledBack,
    /** The connection died BEFORE commit() was called, with autocommit off and no COMMIT in the SQL. Beyond Marten. */
    DiedUncommitted,
    /** 40001: the snapshot the operations were computed from is invalid. Never replay (#5528). */
    StaleSnapshot,
    /**
     * Handler level only: the decision was made from state that moved (40001, MT003 expected-version mismatch, an
     * optimistic ConcurrencyException). Re-running load -> decide -> append from a fresh read is safe; replaying the
     * built SQL is not.
     */
    Conflict,
    /** A replay produces the same error. */
    Deterministic,
    /** The outcome is unknown: a COMMIT may have been in flight. Poisons the batch. */
    Unknown,
}

/** Where in an attempt the failure was raised. The classifier needs the call site, not just the type. */
enum class Phase { Acquire, Begin, Execute, Commit, AfterCommit }

/**
 * Which retries beyond Marten's .NET rules are on. Decided 2026-12-21 (Jeremy): go beyond Marten wherever the JVM can
 * prove an attempt left nothing behind, so [Default] is [BeyondMarten]. They apply only to transactions the library
 * owns; a caller-owned transaction is never retried, and under a Spring-managed transaction the library knows neither
 * the call site nor the phase, so such sessions must use [MartenParity].
 *
 * - [retryNotStarted]: anything thrown by `getConnection()` (`Phase.Acquire`): pool exhaustion, or a pool that cannot
 *   connect at all. Nothing of the unit of work was sent.
 * - [retryDiedBeforeCommit]: the connection died before `commit()` was called, autocommit off, no COMMIT in the text.
 * - [maxTimeoutReplays]: a socket TIMEOUT before commit is just as provably uncommitted, but each replay holds the
 *   caller for another full `socketTimeout` (Marten's reason for #5566), and against a responsive server the original
 *   statement is still running (measured), so timeouts get at most this many replays. Connection deaths (reset, EOF,
 *   killed or restarted backend) use the policy's whole attempt budget.
 *
 * Server-side requirement for [retryDiedBeforeCommit] (measured, FINDINGS Q4): after a partition the old backend sits
 * idle in transaction holding its row locks until the server ends it. Set `idle_in_transaction_session_timeout` or
 * `tcp_user_timeout` on the role (TCP keepalives do not help), and `lock_timeout` on the replay. For [retryNotStarted],
 * keep Hikari's `connectionTimeout` short: every attempt waits it out again.
 */
data class WriteRetryRules(
    val retryNotStarted: Boolean = false,
    val retryDiedBeforeCommit: Boolean = false,
    val maxTimeoutReplays: Int = 0,
) {
    companion object {
        @JvmField val MartenParity = WriteRetryRules()
        @JvmField val BeyondMarten = WriteRetryRules(retryNotStarted = true, retryDiedBeforeCommit = true, maxTimeoutReplays = 1)
        @JvmField val Default = BeyondMarten
    }
}

object SqlStates {
    const val DEADLOCK = "40P01"
    const val TRANSACTION_ROLLBACK = "40000"
    const val SERIALIZATION_FAILURE = "40001"
    const val QUERY_CANCELED = "57014"
    const val IN_FAILED_TRANSACTION = "25P02"
    const val UNIQUE_VIOLATION = "23505"
    const val LOCK_NOT_AVAILABLE = "55P03"

    /** Marten's `s_retryable` (ResilientPipelineBuilderExtensions.cs:170-198), unchanged. */
    @JvmField val RETRYABLE: Set<String> = hashSetOf(
        "40P01", "40000",
        "53000", "53100", "53200", "53300", "53400",
        "55000", "55006", "55P03",
        "57P03",
        "58000", "58030",
    )

    /** Server errors that mean "this backend is going away" (FATAL admin/crash shutdown, idle timeouts). */
    @JvmField val CONNECTION_DEATH: Set<String> = hashSetOf("57P01", "57P02", "57P05", "25P03")
}

/**
 * The write classifier. Same principle as Marten's: the bar is not "was this transient" but "do we KNOW the previous
 * attempt left nothing behind".
 *
 * Walks the graph: the node, `cause`, `SQLException.nextException`, and every member of an
 * [AggregateFailureException]. Depth-capped. pgJDBC chains a 25P02 to the transaction's first error through
 * `initCause`, so the walk sees the real cause; 25P02 itself is NOT on the allowlist and therefore keeps the result
 * Deterministic, which is what stops a caller-owned transaction from replaying a 40P01 into a dead transaction.
 */
object WriteRetryClassifier {

    @JvmStatic
    fun isSafeToRetry(e: Throwable): Boolean = classify(e, Phase.Execute, WriteRetryRules.MartenParity, ownsTransaction = true).let {
        it == Outcome.RolledBack
    }

    @JvmStatic
    fun classify(e: Throwable, phase: Phase, rules: WriteRetryRules, ownsTransaction: Boolean): Outcome {
        val acc = Acc()
        walk(e, acc, 0)
        return decide(acc, phase, rules, ownsTransaction)
    }

    fun decide(acc: Acc, phase: Phase, rules: WriteRetryRules, ownsTransaction: Boolean): Outcome {
        // Everything at Phase.Acquire was thrown by getConnection(): pool exhaustion, or a pool whose connect attempts
        // fail (Hikari then carries the connect failure's 08001 and chains it; measured). Nothing was sent. A
        // deterministic server answer to the connect itself (28P01 bad password, 3D000 no such database) stays
        // Deterministic: safe to replay, but pointless.
        //
        // Only a JDBC failure counts as "getConnection() failed": a strategy's own refusal before it asks for a
        // connection (the ambient-transaction guard, a misconfiguration) carries none, and is Deterministic (#10; it
        // was classified NotStarted and re-run until the attempts ran out).
        if (phase == Phase.Acquire && rules.retryNotStarted &&
            (acc.sawPoolRefusal || acc.sawWire || acc.sawServerError || acc.sawConnectionDeath)) {
            return if (acc.sawServerError && !acc.everyServerErrorRetryable) Outcome.Deterministic else Outcome.NotStarted
        }
        if (acc.sawPoolRefusal) acc.sawWire = true // a pool refusal anywhere else is not provably "nothing sent"

        if (acc.sawWire || acc.sawConnectionDeath) {
            val provablyUncommitted = rules.retryDiedBeforeCommit && ownsTransaction &&
                (phase == Phase.Execute || phase == Phase.Begin)
            if (!provablyUncommitted) return Outcome.Unknown
            if (acc.sawStaleSnapshot) return Outcome.StaleSnapshot
            if (acc.sawServerError && !acc.everyServerErrorRetryable) return Outcome.Deterministic
            return Outcome.DiedUncommitted
        }
        if (acc.sawStaleSnapshot) return Outcome.StaleSnapshot
        if (acc.sawServerError) return if (acc.everyServerErrorRetryable) Outcome.RolledBack else Outcome.Deterministic
        if (acc.sawConflict) return Outcome.Conflict
        return if (acc.sawRetryableWrapper) Outcome.RolledBack else Outcome.Deterministic
    }

    fun isRetryable(o: Outcome): Boolean = o == Outcome.NotStarted || o == Outcome.RolledBack || o == Outcome.DiedUncommitted

    /** The evidence walked out of a failure; public so marten's handler pipeline can classify at handler level. */
    class Acc {
        var sawWire = false
        var sawPoolRefusal = false
        var sawServerError = false
        var sawConnectionDeath = false
        var everyServerErrorRetryable = true
        var sawStaleSnapshot = false
        var sawRetryableWrapper = false
        var sawTimeout = false
        /** Set by the handler-level walk: 40001, MT003 or an optimistic-concurrency domain exception was seen. */
        var sawConflict = false
        /** When true, conflicts are classified as Conflict instead of StaleSnapshot / Deterministic. */
        var handlerLevel = false
    }

    fun walk(t: Throwable, acc: Acc, depth: Int) {
        if (depth > 32) return
        when (t) {
            is AggregateFailureException -> {
                for (f in t.failures) walk(f, acc, depth + 1)
                return // members are also suppressed; do not double-walk
            }
            is PSQLException -> {
                val sem = t.serverErrorMessage
                if (sem != null) {
                    val s = t.sqlState
                    if (s in SqlStates.CONNECTION_DEATH || (s != null && s.startsWith("08"))) {
                        acc.sawConnectionDeath = true
                    } else if (acc.handlerLevel && (s == SqlStates.SERIALIZATION_FAILURE || s == "MT003")) {
                        acc.sawConflict = true
                    } else {
                        acc.sawServerError = true
                        if (s == SqlStates.SERIALIZATION_FAILURE) acc.sawStaleSnapshot = true
                        if (s !in SqlStates.RETRYABLE) acc.everyServerErrorRetryable = false
                    }
                    if (s == SqlStates.QUERY_CANCELED) acc.sawTimeout = true
                } else {
                    // Client side. 08xxx (I/O, closed connection) is a wire failure; anything else (22023 too many
                    // parameters, 0A000, a bind error) is the driver refusing before or while sending: deterministic.
                    val s = t.sqlState
                    if (s != null && s.startsWith("08") || t.cause is IOException) acc.sawWire = true
                    else { acc.sawServerError = true; acc.everyServerErrorRetryable = false }
                }
            }
            is SQLTransientConnectionException -> { acc.sawPoolRefusal = true; acc.sawTimeout = true }
            is BatchUpdateException -> {} // a wrapper: walk cause + nextException below
            is SQLException -> {
                // Another driver/pool wrapper (e.g. Hikari's SQLException("Connection is closed")): unknown.
                if (t.cause == null && t.nextException == null) acc.sawWire = true
            }
            is java.net.SocketTimeoutException -> { acc.sawWire = true; acc.sawTimeout = true }
            is IOException -> acc.sawWire = true
            is TimeoutException -> { acc.sawWire = true; acc.sawTimeout = true }
            is InterruptedException, is CancellationException -> acc.sawWire = true
            // Marten's MartenCommandException/EventLoaderException: the batch reached the server and came back, and our own
            // result handling threw; the attempt's transaction is rolled back by the executor, so the outcome is known.
            is CommandException -> acc.sawRetryableWrapper = true
            // JasperFx's EventStreamUnexpectedMaxEventIdException and the document exceptions are ConcurrencyExceptions
            is ConcurrencyException, is ConcurrentUpdateException ->
                if (acc.handlerLevel) acc.sawConflict = true
        }
        val c = t.cause
        if (c != null && c !== t) walk(c, acc, depth + 1)
        if (t is SQLException) {
            val n = t.nextException
            if (n != null && n !== c) walk(n, acc, depth + 1)
        }
    }
}

/**
 * The read classifier (Marten's `AddMartenDefaults`): retry any driver failure, up to 4 attempts at 50/100/200 ms,
 * unless a timeout is anywhere in the graph (#5566: a retry would hold the caller that long again). Marten matches the
 * OUTERMOST type, so domain exceptions are never retried on reads.
 *
 * Timeouts on the JVM: a `SocketTimeoutException` cause (pgJDBC `socketTimeout`), SQLSTATE 57014 (server
 * `statement_timeout` or a cancel), `java.util.concurrent.TimeoutException`, and Hikari's
 * `SQLTransientConnectionException` (it waited `connectionTimeout`, like Npgsql's pool-exhaustion TimeoutException).
 */
object ReadRetryClassifier {
    @JvmStatic
    fun shouldRetry(e: Throwable): Boolean {
        if (e !is SQLException && e !is CommandException) return false
        val acc = WriteRetryClassifier.Acc()
        WriteRetryClassifier.walk(e, acc, 0)
        return !acc.sawTimeout
    }
}
