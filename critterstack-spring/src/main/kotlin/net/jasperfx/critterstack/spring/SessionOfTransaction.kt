package net.jasperfx.critterstack.spring

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.sessions.JoinedSession
import net.jasperfx.weasel.AttemptContext
import net.jasperfx.weasel.ConnectionWork
import net.jasperfx.weasel.TransactionStrategy
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.SQLException
import java.util.IdentityHashMap
import javax.sql.DataSource

/**
 * The session of one Spring transaction, and its place in that transaction: what [TransactionBoundSession] binds with
 * `TransactionSynchronizationManager`. It flushes once in [beforeCommit], and makes sure queued work never disappears
 * behind a commit that succeeded.
 */
internal class SessionOfTransaction(store: DocumentStore, options: SessionOptions, private val dataSource: DataSource) :
    TransactionSynchronization, TransactionStrategy {
    private val transactions = JoinedTransactions(dataSource)
    private val afterCommit = ArrayList<Runnable>()

    /** By the savepoint object: what was queued, and how many after-commit actions were waiting. */
    private var savepoints: IdentityHashMap<Any, Pair<JoinedSession.Savepoint, Int>>? = null

    val joined: JoinedSession = JoinedSession.open(store, options, this)

    // ---- the session's transactions: JoinedTransactions, with the after-commit work kept here ----

    override fun ownsTransaction(): Boolean = false

    override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R = transactions.inTransaction(ctx, attempt, work)

    override fun <R> read(attempt: Int, work: ConnectionWork<R>): R = transactions.read(attempt, work)

    /** Kept in one list, so that a nested transaction's rollback can take back what it added. */
    override fun afterCommit(ctx: AttemptContext, action: Runnable) { afterCommit.add(action) }

    // ---- the transaction's end, in Spring's order; getOrder() is the interface's lowest precedence ----

    override fun beforeCommit(readOnly: Boolean) {
        joined.failure?.let {
            throw SessionFlushException("The transaction cannot commit, because work of its DocumentSession failed: ${it.message}", it)
        }
        try {
            joined.saveForCommit(FLUSHED)
        } catch (e: Exception) {
            // From a beforeCommit callback Spring rolls back for an unchecked exception that is not one of its own.
            // After a checked one it does not, and it takes a TransactionException for a failed COMMIT and does not
            // either: giving the connection back then commits what the transaction wrote (measured).
            if (e is RuntimeException && e !is TransactionException) throw e
            throw SessionFlushException("The DocumentSession could not be flushed before the commit: ${e.message}", e)
        }
    }

    /**
     * Work queued by a session first used while the `beforeCommit` callbacks were already running has nothing left to
     * save it, and Spring only logs what this callback throws. So the commit is made to fail, in two halves:
     *
     * - a statement that fails, after which the server answers the `COMMIT` with a rollback;
     * - Spring's rollback-only mark, which turns that into an `UnexpectedRollbackException`. The driver says nothing:
     *   pgJDBC 42.7.15 returns normally from a `commit()` the server answered with `ROLLBACK` (measured).
     *
     * A transaction manager that keeps its rollback-only mark elsewhere (JPA's) reports nothing, and the log is then
     * the only sign; the transaction is rolled back whole either way.
     */
    override fun beforeCompletion() {
        if (!joined.hasPendingWork || joined.failure != null || rollingBack()) return
        LOG.log(System.Logger.Level.ERROR, TOO_LATE)
        val connection = DataSourceUtils.getConnection(dataSource)
        try {
            connection.createStatement().use { it.execute(FAIL_TRANSACTION) }
        } catch (_: SQLException) {
            // the point of it
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource)
        }
        (TransactionSynchronizationManager.getResource(dataSource) as? ConnectionHolder)?.setRollbackOnly()
    }

    override fun afterCommit() {
        joined.seal(COMMITTED)
        for (i in afterCommit.indices) afterCommit[i].run()
    }

    override fun afterCompletion(status: Int) {
        // only a session first used after the commit can get here with work: every earlier one was stopped above
        if (status == TransactionSynchronization.STATUS_COMMITTED && joined.hasPendingWork) LOG.log(System.Logger.Level.ERROR, COMMITTED)
        joined.close()
    }

    // ---- PROPAGATION_NESTED ----

    override fun savepoint(savepoint: Any) {
        (savepoints ?: IdentityHashMap<Any, Pair<JoinedSession.Savepoint, Int>>().also { savepoints = it })[savepoint] =
            joined.savepoint() to afterCommit.size
    }

    override fun savepointRollback(savepoint: Any) {
        val mark = savepoints?.get(savepoint)
        joined.rollbackTo(mark?.first)
        val kept = mark?.second ?: 0
        while (afterCommit.size > kept) afterCommit.removeLast()
    }

    /**
     * True when the transaction is on its way to a rollback, which drops the queued work as it should. Spring does not
     * say so in this callback, so the stack is asked; only a transaction that still holds queued work gets here. A
     * wrong "no" costs a round trip on a transaction that is rolled back anyway.
     */
    private fun rollingBack(): Boolean = StackWalker.getInstance().walk { frames ->
        frames.anyMatch { it.methodName == "processRollback" && it.className == AbstractPlatformTransactionManager::class.java.name }
    }

    private companion object {
        private val LOG: System.Logger = System.getLogger(TransactionBoundSession::class.java.name)

        const val FLUSHED = "The DocumentSession was flushed for the commit of its transaction, and nothing would save this write. " +
            "A transaction callback is running after the flush: give it a higher precedence (@Order on a BEFORE_COMMIT listener) so that it runs before."

        const val COMMITTED = "The transaction of this DocumentSession has committed, and nothing would save this write. " +
            "In an after-commit callback, write in a new transaction (Propagation.REQUIRES_NEW)."

        const val TOO_LATE = "Work was queued on the DocumentSession while its transaction was already committing, and nothing would save it, " +
            "so the transaction is rolled back. Give the BEFORE_COMMIT listener that queued it an @Order, or have it call saveChanges()."

        const val FAIL_TRANSACTION = "do \$\$ begin raise exception 'work was queued on a DocumentSession too late to be saved'; end \$\$"
    }
}
