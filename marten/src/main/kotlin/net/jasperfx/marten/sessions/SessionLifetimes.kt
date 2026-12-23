package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.weasel.AggregateFailureException
import net.jasperfx.weasel.AmbientTransactionDetector
import net.jasperfx.weasel.AmbientTransactionException
import net.jasperfx.weasel.AttemptContext
import net.jasperfx.weasel.BatchExecutor
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.CallerOwnedTransaction
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.TransactionStrategy
import net.jasperfx.weasel.UnitOfWork
import java.sql.Connection

/**
 * Where a session's connections and transactions come from: Marten's `IConnectionLifetime`. A session never exposes
 * its connection; everything it sends goes through one of these.
 */
internal interface SessionLifetime {
    /** A batch for this lifetime's reads, carrying the session's timeout. */
    fun newBatch(): BatchedQuery

    /** Run [batch] in one round trip. */
    fun executeRead(batch: BatchedQuery)

    /** Write [unitOfWork] and, where the lifetime owns the transaction, commit it. Throws when nothing was committed. */
    fun commit(unitOfWork: UnitOfWork)

    /** Run [action] once the transaction [commit] wrote into has really committed. */
    fun afterCommit(action: Runnable)

    /** Roll back and release whatever is held. */
    fun close()
}

/**
 * The default, at read committed: Marten's `AutoClosingLifetime`. Nothing is held between calls. A read takes a
 * pooled connection in autocommit for one round trip; a save runs in a transaction of its own on a connection of its
 * own, and may be re-run by the store's write retry rules, on a new connection each time.
 */
internal class AutoClosingLifetime(private val store: DocumentStore, private val timeoutMillis: Long) : SessionLifetime {
    private var executor: BatchExecutor? = null

    override fun newBatch(): BatchedQuery {
        val batch = BatchedQuery(store.ownedTransactions, store.readPolicy, store.compositeCache)
        batch.commandTimeoutMillis = timeoutMillis
        batch.sqlLogger = store.sqlLogger
        batch.observer = store.options.observer
        return batch
    }

    override fun executeRead(batch: BatchedQuery) = batch.execute()

    override fun commit(unitOfWork: UnitOfWork) {
        val ex = executor ?: BatchExecutor(store.ownedTransactions, store.writePolicy).also {
            it.observer = store.options.observer
            it.commandTimeoutMillis = timeoutMillis
            it.sqlLogger = store.sqlLogger
            executor = it
        }
        ex.execute(unitOfWork)
    }

    override fun afterCommit(action: Runnable) = action.run()

    override fun close() {}
}

/**
 * Repeatable read and serializable: Marten's `TransactionalConnection`. The session takes a connection at its first
 * read (or at its save, when it never read) and holds that transaction, and so its snapshot, until `saveChanges()` or
 * `close()`. A save is attempted once: re-running it would write decisions made on a snapshot that is gone (marten
 * #5528). After a save, committed or failed, the connection goes back and the next call starts a new transaction.
 */
internal class HeldTransactionLifetime(
    private val store: DocumentStore,
    private val isolation: IsolationLevel,
    private val timeoutMillis: Long,
) : SessionLifetime {
    private var connection: Connection? = null
    private val executor = BatchExecutor(store.ownedTransactions, store.writePolicy).also {
        it.observer = store.options.observer
        it.commandTimeoutMillis = timeoutMillis
        it.sqlLogger = store.sqlLogger
    }

    private fun connection(): Connection {
        connection?.let { return it }
        val dataSource = store.options.dataSource
        if (AmbientTransactionDetector.defaultDetector().transactionBoundTo(dataSource)) throw AmbientTransactionException()
        val opened = dataSource.connection
        try {
            opened.autoCommit = false
            opened.transactionIsolation = isolation.jdbcLevel
        } catch (e: Throwable) {
            try { opened.close() } catch (c: Throwable) { e.addSuppressed(c) }
            throw e
        }
        connection = opened
        return opened
    }

    override fun newBatch(): BatchedQuery {
        val batch = BatchedQuery(store.ownedTransactions, store.readPolicy, store.compositeCache)
        batch.commandTimeoutMillis = timeoutMillis
        batch.sqlLogger = store.sqlLogger
        batch.observer = store.options.observer
        return batch
    }

    override fun executeRead(batch: BatchedQuery) = batch.executeOn(connection())

    override fun commit(unitOfWork: UnitOfWork) {
        val transaction = CallerOwnedTransaction(connection())
        try {
            executor.executeOn(transaction, unitOfWork)
            transaction.commit()
        } catch (e: Throwable) {
            release(e)
            throw e
        }
        release(null)
    }

    override fun afterCommit(action: Runnable) = action.run()

    override fun close() = release(null)

    /** Roll back what is open (a no-op after a commit) and give the connection back. Never replaces [cause]. */
    private fun release(cause: Throwable?) {
        val held = connection ?: return
        connection = null
        try {
            if (!held.isClosed) held.rollback()
        } catch (e: Throwable) {
            cause?.addSuppressed(e)
        }
        try {
            held.close()
        } catch (e: Throwable) {
            cause?.addSuppressed(e)
        }
    }
}

/**
 * A session inside a transaction someone else runs: one attempt of the command pipeline, on that attempt's
 * connection. The session never commits, rolls back or re-runs; `saveChanges()` writes the composite and returns, and
 * what must wait for the commit is handed to the [strategy]. Not offered to applications: a session exposes no
 * connection and joins none (#19, #20).
 */
internal class BoundLifetime(
    private val store: DocumentStore,
    private val connection: Connection,
    private val strategy: TransactionStrategy,
    private val context: AttemptContext,
    private val timeoutMillis: Long,
    private val kind: CommandKind,
) : SessionLifetime {
    override fun newBatch(): BatchedQuery {
        val batch = BatchedQuery(store.ownedTransactions, store.readPolicy, store.compositeCache)
        batch.commandTimeoutMillis = timeoutMillis
        batch.sqlLogger = store.sqlLogger
        batch.observer = store.options.observer
        return batch
    }

    override fun executeRead(batch: BatchedQuery) = batch.executeOn(connection)

    override fun commit(unitOfWork: UnitOfWork) {
        unitOfWork.build()
        val failures = unitOfWork.failures
        failures.clear()
        context.sentWrites = true
        for (i in 0 until unitOfWork.pageCount) {
            val page = unitOfWork.page(i)
            if (page.containsTransactionControl) context.sqlMayCommit = true
            store.pageExecutor.executePage(connection, page, failures, timeoutMillis, context.observer)
        }
        if (failures.isNotEmpty()) throw if (failures.size == 1) failures[0] else AggregateFailureException(ArrayList(failures))
        context.observer.flushed(kind, unitOfWork.pageCount, unitOfWork.operations.size)
    }

    override fun afterCommit(action: Runnable) = strategy.afterCommit(context, action)

    override fun close() {}
}
