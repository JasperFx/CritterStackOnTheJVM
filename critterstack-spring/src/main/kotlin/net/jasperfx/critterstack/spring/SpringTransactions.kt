package net.jasperfx.critterstack.spring

import net.jasperfx.weasel.AttemptContext
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.weasel.Phase
import org.springframework.core.Ordered
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.transaction.NoTransactionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.interceptor.TransactionAspectSupport
import org.springframework.transaction.support.DefaultTransactionDefinition
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import javax.sql.DataSource

/**
 * Mode B: the PIPELINE starts the Spring transaction (through the PlatformTransactionManager), so other Spring-managed
 * writes on the same DataSource (Modulith's publication rows, JdbcTemplate, ...) join it, while the pipeline still
 * knows the phase:
 *
 * - `getTransaction()` is [Phase.Acquire]: Hikari exhaustion arrives as `CannotCreateTransactionException` wrapping
 *   `SQLTransientConnectionException`, and nothing was sent.
 * - Our own synchronization, registered LAST with the lowest precedence, sets [Phase.Commit] in `beforeCommit`, so
 *   every other `beforeCommit` callback runs while the phase is still Execute, and only Spring's `doCommit` (the real
 *   COMMIT) runs under Commit.
 * - A second synchronization with the HIGHEST precedence sets [Phase.AfterCommit] first thing in `afterCommit`.
 *
 * It refuses to run inside an existing transaction: joining one is mode C, and its retries would be unsound.
 */
class SpringStartedTransactions(
    private val txManager: PlatformTransactionManager,
    private val dataSource: DataSource,
    isolation: Int = Connection.TRANSACTION_READ_COMMITTED,
    /** Test hook, same contract as CommandPipeline.phaseHook. */
    private val phaseHook: ((Phase, Int, Connection?) -> Unit)? = null,
) : CommandPipeline.Transactions {
    private val definition = DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRED).apply {
        // READ COMMITTED is PostgreSQL's default: leave it alone, or Spring sends SET ... ISOLATION LEVEL per transaction.
        isolationLevel = if (isolation == Connection.TRANSACTION_READ_COMMITTED) TransactionDefinition.ISOLATION_DEFAULT else isolation
    }

    override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, body: (Connection) -> R): R {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "Mode B starts its own transaction; a transaction is already active here. Use JoinedTransactions (mode C)."
        }
        ctx.phase = Phase.Acquire
        phaseHook?.invoke(Phase.Acquire, attempt, null)
        val status = txManager.getTransaction(definition)
        try {
            ctx.phase = Phase.Execute
            val conn = DataSourceUtils.getConnection(dataSource)
            val r = try { body(conn) } finally { DataSourceUtils.releaseConnection(conn, dataSource) }
            TransactionSynchronizationManager.registerSynchronization(CommitStarted(ctx, attempt))
            TransactionSynchronizationManager.registerSynchronization(CommitDone(ctx))
            txManager.commit(status)
            ctx.phase = Phase.AfterCommit
            return r
        } catch (e: Throwable) {
            if (!status.isCompleted) try { txManager.rollback(status) } catch (r: Throwable) { e.addSuppressed(r) }
            throw e
        }
    }

    override fun afterCommit(ctx: AttemptContext, action: Runnable) = registerAfterCommit(action)

    private inner class CommitStarted(val ctx: AttemptContext, val attempt: Int) : TransactionSynchronization, Ordered {
        override fun getOrder() = Ordered.LOWEST_PRECEDENCE
        override fun beforeCommit(readOnly: Boolean) {
            phaseHook?.invoke(Phase.Commit, attempt, null)
            ctx.phase = Phase.Commit
        }
    }

    private class CommitDone(val ctx: AttemptContext) : TransactionSynchronization, Ordered {
        override fun getOrder() = Ordered.HIGHEST_PRECEDENCE
        override fun afterCommit() { ctx.phase = Phase.AfterCommit }
    }
}

/**
 * Mode C: join the caller's Spring transaction. Same physical connection as JdbcTemplate (DataSourceUtils), never
 * commits, rolls back or closes it, never re-runs (ownsTransaction = false), and marks the transaction rollback-only
 * when its own work fails, so a caller that catches the exception cannot commit half a unit of work.
 */
class JoinedTransactions(private val dataSource: DataSource) : CommandPipeline.Transactions {
    override val ownsTransaction get() = false

    override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, body: (Connection) -> R): R {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "JoinedTransactions needs an active Spring transaction (e.g. @Transactional) to join."
        }
        ctx.phase = Phase.Execute
        val conn = DataSourceUtils.getConnection(dataSource)
        try {
            return body(conn)
        } catch (e: Throwable) {
            // Only when our writes reached the transaction: a refused command (decide threw) left nothing to undo.
            if (ctx.sentWrites) markRollbackOnly()
            throw e
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource)
        }
    }

    override fun afterCommit(ctx: AttemptContext, action: Runnable) = registerAfterCommit(action)

    /**
     * Global rollback-only on the connection holder, so the caller's commit fails LOUDLY with
     * UnexpectedRollbackException (measured: a local rollback-only on the declarative status makes Spring roll back
     * silently at commit, and a caller that swallowed our exception would think it committed). Inside a NESTED scope
     * (the status holds a savepoint) only that scope is marked, so the outer transaction can go on.
     */
    private fun markRollbackOnly() {
        val status = try { TransactionAspectSupport.currentTransactionStatus() } catch (_: NoTransactionException) { null }
        if (status != null && status.hasSavepoint()) status.setRollbackOnly()
        else (TransactionSynchronizationManager.getResource(dataSource) as? ConnectionHolder)?.setRollbackOnly()
    }
}

internal fun registerAfterCommit(action: Runnable) {
    TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
        override fun afterCommit() = action.run()
    })
}
