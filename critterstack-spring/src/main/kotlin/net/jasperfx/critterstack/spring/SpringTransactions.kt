package net.jasperfx.critterstack.spring

import net.jasperfx.weasel.AttemptContext
import net.jasperfx.weasel.ConnectionWork
import net.jasperfx.weasel.Phase
import net.jasperfx.weasel.TransactionStrategy
import org.springframework.core.Ordered
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.NoTransactionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.interceptor.TransactionAspectSupport
import org.springframework.transaction.support.DefaultTransactionDefinition
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.util.ObjectUtils
import java.sql.Connection
import javax.sql.DataSource

/**
 * Mode B: the PIPELINE starts the Spring transaction (through the PlatformTransactionManager), so other Spring-managed
 * writes on the same DataSource (Modulith's publication rows, JdbcTemplate, ...) join it, while the pipeline still
 * knows the phase:
 *
 * - `getTransaction()` is [Phase.Acquire]: Hikari exhaustion arrives as `CannotCreateTransactionException` wrapping
 *   `SQLTransientConnectionException`, and nothing was sent.
 * - `status.flush()` right before the commit sends a JPA `EntityManager`'s changes while the phase is still Execute. With
 *   nothing to flush it sends nothing.
 * - Our own synchronization, registered LAST with the lowest precedence, sets [Phase.Commit] in `beforeCommit`, so
 *   every other `beforeCommit` callback runs while the phase is still Execute, and only Spring's `doCommit` (the real
 *   COMMIT) runs under Commit.
 * - A second synchronization with the HIGHEST precedence sets [Phase.AfterCommit] first thing in `afterCommit`.
 *
 * It refuses to run inside an existing transaction: joining one is mode C, and its retries would be unsound. It also
 * refuses a transaction manager of another DataSource, whose transaction the store's work would not be part of.
 */
class SpringStartedTransactions(
    private val txManager: PlatformTransactionManager,
    private val dataSource: DataSource,
    isolation: Int,
) : TransactionStrategy {
    /** READ COMMITTED, PostgreSQL's default. */
    constructor(txManager: PlatformTransactionManager, dataSource: DataSource) : this(txManager, dataSource, Connection.TRANSACTION_READ_COMMITTED)

    private val definition = DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRED).apply {
        // READ COMMITTED is PostgreSQL's default: leave it alone, or Spring sends SET ... ISOLATION LEVEL per transaction.
        isolationLevel = if (isolation == Connection.TRANSACTION_READ_COMMITTED) TransactionDefinition.ISOLATION_DEFAULT else isolation
    }

    override fun ownsTransaction(): Boolean = true

    override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "Mode B starts its own transaction; a transaction is already active here. Use JoinedTransactions (mode C)."
        }
        ctx.phase = Phase.Acquire
        ctx.observer.phaseStarted(Phase.Acquire, attempt)
        val status = txManager.getTransaction(definition)
        try {
            // Still Acquire: a transaction manager that takes its connection late (JPA's, on a pool with auto-commit off) takes it here.
            requireTransactionOn(dataSource, txManager)
            ctx.phase = Phase.Execute
            ctx.observer.phaseStarted(Phase.Execute, attempt)
            val conn = DataSourceUtils.getConnection(dataSource)
            val r = try { work.run(conn) } finally { DataSourceUtils.releaseConnection(conn, dataSource) }
            TransactionSynchronizationManager.registerSynchronization(CommitStarted(ctx, attempt))
            TransactionSynchronizationManager.registerSynchronization(CommitDone(ctx, attempt))
            // Still Execute: what other resources of the transaction have queued (a JPA EntityManager's changes) is sent
            // here and not inside the commit, so a connection that dies on it is known to have committed nothing (#14).
            status.flush()
            txManager.commit(status)
            ctx.phase = Phase.AfterCommit
            return r
        } catch (e: Throwable) {
            if (!status.isCompleted) try { txManager.rollback(status) } catch (r: Throwable) { e.addSuppressed(r) }
            throw e
        }
    }

    /** A read outside any transaction: Spring's connection for the DataSource (a pooled one, in autocommit). */
    override fun <R> read(attempt: Int, work: ConnectionWork<R>): R = readThroughSpring(dataSource, work)

    override fun afterCommit(ctx: AttemptContext, action: Runnable) = registerAfterCommit(action)

    private class CommitStarted(val ctx: AttemptContext, val attempt: Int) : TransactionSynchronization, Ordered {
        override fun getOrder() = Ordered.LOWEST_PRECEDENCE
        override fun beforeCommit(readOnly: Boolean) {
            // Reported BEFORE the phase moves, as OwnedTransactions does: an observer that throws fails before COMMIT.
            ctx.observer.phaseStarted(Phase.Commit, attempt)
            ctx.phase = Phase.Commit
        }
    }

    private class CommitDone(val ctx: AttemptContext, val attempt: Int) : TransactionSynchronization, Ordered {
        override fun getOrder() = Ordered.HIGHEST_PRECEDENCE
        override fun afterCommit() {
            ctx.phase = Phase.AfterCommit
            ctx.observer.phaseStarted(Phase.AfterCommit, attempt)
        }
    }
}

/**
 * Mode C: join the caller's Spring transaction. Same physical connection as JdbcTemplate (DataSourceUtils), never
 * commits, rolls back or closes it, never re-runs (ownsTransaction = false), and marks the transaction rollback-only
 * when its own work fails, so a caller that catches the exception cannot commit half a unit of work.
 */
class JoinedTransactions(private val dataSource: DataSource) : TransactionStrategy {
    override fun ownsTransaction(): Boolean = false

    override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "JoinedTransactions needs an active Spring transaction (e.g. @Transactional) to join."
        }
        requireTransactionOn(dataSource)
        ctx.phase = Phase.Execute
        ctx.observer.phaseStarted(Phase.Execute, attempt)
        val conn = DataSourceUtils.getConnection(dataSource)
        try {
            return work.run(conn)
        } catch (e: Throwable) {
            // Only when our writes reached the transaction: a refused command (decide threw) left nothing to undo.
            if (ctx.sentWrites) refuseCommit(e)
            throw e
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource)
        }
    }

    /**
     * Inside a Spring transaction: its connection, so the read sees the transaction's own uncommitted writes. Outside
     * one: a pooled connection in autocommit. Never a transaction of the strategy's own.
     */
    override fun <R> read(attempt: Int, work: ConnectionWork<R>): R = readThroughSpring(dataSource, work)

    override fun afterCommit(ctx: AttemptContext, action: Runnable) = registerAfterCommit(action)

    /**
     * Make the caller's commit fail LOUDLY, whatever it does with the exception. Inside a NESTED scope (the status
     * holds a savepoint) only that scope is marked, so the outer transaction can go on. Otherwise two marks, because
     * no single one reaches every transaction manager:
     *
     * - Spring's global rollback-only mark on the connection holder: `JdbcTransactionManager`'s commit then throws
     *   UnexpectedRollbackException. (A local mark on the declarative status rolls back silently: measured.)
     * - [CommitRefused], for a manager that never reads that mark: `JpaTransactionManager` asks its EntityTransaction
     *   only, and committed half a unit of work (measured, #14).
     */
    private fun refuseCommit(cause: Throwable) {
        val status = try { TransactionAspectSupport.currentTransactionStatus() } catch (_: NoTransactionException) { null }
        if (status != null && status.hasSavepoint()) return status.setRollbackOnly()
        (TransactionSynchronizationManager.getResource(dataSource) as? ConnectionHolder)?.setRollbackOnly()
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(CommitRefused(cause))
        }
    }

    /**
     * Not a Spring `TransactionException`, `UnexpectedRollbackException` included: from a `beforeCommit` callback Spring
     * takes one for a COMMIT that failed and does not roll back, and giving the connection back then commits (measured).
     */
    private class CommitRefused(private val cause: Throwable) : TransactionSynchronization {
        override fun beforeCommit(readOnly: Boolean): Unit =
            throw SessionFlushException("The transaction cannot commit, because work of the store in it failed: ${cause.message}", cause)
    }
}

/**
 * Refuse a Spring transaction that is not one on [dataSource]: another DataSource's transaction manager started it.
 * `DataSourceUtils` would hand out a connection in autocommit there, and every statement would commit by itself.
 * Nothing is sent: the driver answers `getAutoCommit` from its own state. [startedBy] is the transaction manager when
 * the store itself used it (mode B).
 */
internal fun requireTransactionOn(dataSource: DataSource, startedBy: PlatformTransactionManager? = null) {
    val holder = TransactionSynchronizationManager.getResource(dataSource) as? ConnectionHolder
    if (holder == null || holder.connection.autoCommit) throw IllegalTransactionStateException(
        "A Spring transaction is active, but it is not a transaction on the store's DataSource, so the store's work would commit by itself " +
            "instead of with it. The store's DataSource is ${ObjectUtils.identityToString(dataSource)}, and the transaction's is ${transactionsOwn(dataSource, startedBy)}. " +
            "Start the transaction with the transaction manager of the store's DataSource (@Transactional(transactionManager = ...) where there are several).")
}

/** What the current transaction is on, by class and identity only: a DataSource's own text may hold its URL. */
private fun transactionsOwn(storesOwn: DataSource, startedBy: PlatformTransactionManager?): String {
    val others = TransactionSynchronizationManager.getResourceMap().keys.filter { it is DataSource && it !== storesOwn }
    val bound = if (others.isEmpty()) "not bound to the thread" else others.joinToString { ObjectUtils.identityToString(it) }
    return if (startedBy == null) bound else "$bound (transaction manager ${ObjectUtils.identityToString(startedBy)})"
}

/** Spring's connection for [dataSource]: the bound transaction's when one is active, else a pooled one. */
internal fun <R> readThroughSpring(dataSource: DataSource, work: ConnectionWork<R>): R {
    val conn = DataSourceUtils.getConnection(dataSource)
    try {
        return work.run(conn)
    } finally {
        DataSourceUtils.releaseConnection(conn, dataSource)
    }
}

internal fun registerAfterCommit(action: Runnable) {
    TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
        override fun afterCommit() = action.run()
    })
}
