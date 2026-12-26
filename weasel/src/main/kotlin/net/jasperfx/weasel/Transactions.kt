package net.jasperfx.weasel

import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Mode A, the default (#10, spike 2): the library owns the transaction. Each attempt checks a NEW connection out of
 * the pool, turns autocommit off, runs the work, commits, and returns the connection; a failure before the commit rolls
 * back. Marten's `AutoClosingLifetime`. Because every attempt is a fresh connection and a fresh transaction, a failed
 * attempt whose outcome is known can be re-run.
 *
 * Inside an active framework transaction bound to the SAME DataSource it fails fast with
 * [AmbientTransactionException] (spike 2 Q6), unless built with [AmbientTransactionDetector.NONE].
 *
 * Thread-safe and allocation-free per attempt: all per-attempt state is in the caller's [AttemptContext].
 */
class OwnedTransactions(
    private val dataSource: DataSource,
    /** A `java.sql.Connection.TRANSACTION_*` level; READ COMMITTED (PostgreSQL's default) sends nothing. */
    val isolation: Int,
    private val ambient: AmbientTransactionDetector,
) : TransactionStrategy {
    constructor(dataSource: DataSource) : this(dataSource, Connection.TRANSACTION_READ_COMMITTED, AmbientTransactionDetector.defaultDetector())
    constructor(dataSource: DataSource, isolation: Int) : this(dataSource, isolation, AmbientTransactionDetector.defaultDetector())

    /** Benchmark hook: roll back instead of committing, so a benchmark can replay identical units of work. */
    @JvmField var rollbackInsteadOfCommit = false

    override fun ownsTransaction(): Boolean = true

    override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R {
        if (ambient.transactionBoundTo(dataSource)) throw AmbientTransactionException()
        val observer = ctx.observer
        ctx.afterCommitActions?.clear()
        ctx.phase = Phase.Acquire
        observer.phaseStarted(Phase.Acquire, attempt)
        val conn = dataSource.connection
        try {
            ctx.phase = Phase.Begin
            conn.autoCommit = false
            if (isolation != Connection.TRANSACTION_READ_COMMITTED) conn.transactionIsolation = isolation
            observer.phaseStarted(Phase.Begin, attempt)
            ctx.phase = Phase.Execute
            observer.phaseStarted(Phase.Execute, attempt)
            val r = work.run(conn)
            // Reported BEFORE the phase moves: an observer that throws here fails the attempt before COMMIT is sent.
            observer.phaseStarted(Phase.Commit, attempt)
            ctx.phase = Phase.Commit
            if (rollbackInsteadOfCommit) conn.rollback() else conn.commit()
            ctx.phase = Phase.AfterCommit
            observer.phaseStarted(Phase.AfterCommit, attempt)
            ctx.afterCommitActions?.let { actions ->
                for (i in actions.indices) try { actions[i].run() } catch (_: Throwable) { }
                actions.clear()
            }
            return r
        } catch (e: Throwable) {
            if (ctx.phase != Phase.AfterCommit) rollbackQuietly(conn, e)
            throw e
        } finally {
            try { conn.close() } catch (_: SQLException) { }
        }
    }

    override fun <R> read(attempt: Int, work: ConnectionWork<R>): R {
        val conn = dataSource.connection
        try {
            conn.autoCommit = true
            return work.run(conn)
        } finally {
            try { conn.close() } catch (_: SQLException) { }
        }
    }

    override fun afterCommit(ctx: AttemptContext, action: Runnable) {
        (ctx.afterCommitActions ?: ArrayList<Runnable>(2).also { ctx.afterCommitActions = it }).add(action)
    }

    override fun toString(): String = "OwnedTransactions(isolation=$isolation)"
}

/** #5688/#6074: a failed rollback (e.g. on a broken connection) must never replace the cause. */
internal fun rollbackQuietly(conn: Connection, cause: Throwable) {
    try {
        if (!conn.isClosed) conn.rollback()
    } catch (r: Throwable) {
        cause.addSuppressed(r)
    }
}

/**
 * A transaction the caller owns on a plain JDBC connection: Marten's `ExternalTransaction` (`SessionOptions.ForTransaction`).
 * The library never commits it, never rolls it back, never substitutes its connection, and never re-runs a failure in
 * it (statement 20): it is the plain-JDBC counterpart of the joined mode, so it is also a [TransactionStrategy].
 *
 * The first failure is recorded, so a later 25P02 reports it as its cause (#5578/#5583). After-commit actions wait for
 * [commit]; committing the connection directly skips them, and [rollback] discards them.
 */
class CallerOwnedTransaction(val connection: Connection) : TransactionStrategy {
    var firstFailure: Throwable? = null; private set
    private var afterCommitActions: ArrayList<Runnable>? = null

    init { connection.autoCommit = false }

    override fun ownsTransaction(): Boolean = false

    override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R {
        assertUsable()
        ctx.phase = Phase.Execute
        ctx.observer.phaseStarted(Phase.Execute, attempt)
        try {
            return work.run(connection)
        } catch (e: Throwable) {
            throw noteFailure(e)
        }
    }

    override fun <R> read(attempt: Int, work: ConnectionWork<R>): R {
        assertUsable()
        try {
            return work.run(connection)
        } catch (e: Throwable) {
            throw noteFailure(e)
        }
    }

    override fun afterCommit(ctx: AttemptContext, action: Runnable) {
        (afterCommitActions ?: ArrayList<Runnable>(2).also { afterCommitActions = it }).add(action)
    }

    /** Commit the caller's transaction, then run the after-commit actions the library registered in it. */
    fun commit() {
        connection.commit()
        val actions = afterCommitActions ?: return
        afterCommitActions = null
        for (a in actions) a.run()
    }

    /** Roll the caller's transaction back and discard the after-commit actions registered in it. */
    fun rollback() {
        afterCommitActions = null
        connection.rollback()
    }

    internal fun assertUsable() {
        // #5577: pgJDBC marks a connection that broke as closed and never reopens it onto a new backend, so a closed
        // connection with a failure behind it is reported, not replaced.
        if (connection.isClosed) throw SessionTransactionUnusableException(firstFailure ?: IllegalStateException("connection is closed"))
    }

    internal fun noteFailure(e: Throwable): Throwable {
        val first = firstFailure
        if (first == null) { firstFailure = e; return e }
        // A later 25P02 (or a closed connection) reports the FIRST failure as its cause (#5578/#5583).
        return SessionTransactionUnusableException(first).also { it.addSuppressed(e) }
    }
}

/** Q6: an owned-mode command was called inside an active framework transaction on the same DataSource. */
class AmbientTransactionException : IllegalStateException(
    "An owned-mode command ran inside an active Spring transaction on the same DataSource. It would commit on a " +
        "second connection, independently of the caller's transaction. Opt in to one of: join the caller's transaction " +
        "(mode C, JoinedTransactions), or let the pipeline start the Spring transaction (mode B), or set " +
        "PipelineOptions.allowAmbientTransaction = true (AmbientTransactionDetector.NONE for an OwnedTransactions) " +
        "to run independently on purpose. With the Spring Boot starter, set critterstack.transactions.mode to joined (mode C) or " +
        "spring-started (mode B).")

/**
 * The Spring [AmbientTransactionDetector], WITHOUT a compile-time dependency on Spring: two MethodHandles resolved
 * once, null when Spring is not on the classpath. Spring binds the transaction's ConnectionHolder keyed by the
 * DataSource (unwrapping proxies), so `getResource(ds)` is exactly "is a transaction using this DataSource".
 * In the core on purpose (spike 2 Q6): an application using Spring's transactions without this project's Spring
 * module is still protected.
 */
object AmbientSpring : AmbientTransactionDetector {
    private val getResource: java.lang.invoke.MethodHandle?
    private val actualTransactionActive: java.lang.invoke.MethodHandle?

    init {
        var gr: java.lang.invoke.MethodHandle? = null
        var ata: java.lang.invoke.MethodHandle? = null
        try {
            val c = Class.forName("org.springframework.transaction.support.TransactionSynchronizationManager")
            val l = java.lang.invoke.MethodHandles.publicLookup()
            gr = l.findStatic(c, "getResource", java.lang.invoke.MethodType.methodType(Any::class.java, Any::class.java))
            ata = l.findStatic(c, "isActualTransactionActive", java.lang.invoke.MethodType.methodType(Boolean::class.javaPrimitiveType))
        } catch (_: Throwable) {
        }
        getResource = gr; actualTransactionActive = ata
    }

    @JvmStatic val springPresent: Boolean get() = getResource != null

    override fun transactionBoundTo(dataSource: DataSource): Boolean {
        val gr = getResource ?: return false
        if (!(actualTransactionActive!!.invoke() as Boolean)) return false
        return gr.invoke(dataSource as Any) != null
    }
}
