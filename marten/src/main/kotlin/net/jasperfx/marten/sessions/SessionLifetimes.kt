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
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.ConnectionWork
import net.jasperfx.weasel.Phase
import net.jasperfx.weasel.RetryPolicy
import net.jasperfx.weasel.RowCursor
import net.jasperfx.weasel.TransactionStrategy
import net.jasperfx.weasel.UnitOfWork
import java.sql.Connection
import java.sql.ResultSet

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

    /**
     * A save failed in a before-save listener, or in [commit]. A transaction that outlives the save must not commit
     * after that, whatever its owner does with the exception: a listener may have handed work to the transaction
     * itself (a publication, a callback for its commit) that the save it belongs to did not follow.
     */
    fun saveFailed(e: Throwable) {}

    /** Run [action] once the transaction [commit] wrote into has really committed. */
    fun afterCommit(action: Runnable)

    /**
     * Run [action], which puts the versions a save wrote onto its documents and into the session. Once the save is
     * committed; a lifetime that saves more than once in one transaction runs it sooner ([JoinedLifetime]).
     */
    fun afterWrite(action: Runnable) = afterCommit(action)

    /**
     * True while a transaction is open that outlives the call: one this lifetime holds from an earlier read, or a
     * caller's. Marten's `HasSurvivingTransaction`. False right after a [commit] this lifetime ended itself.
     */
    val transactionIsOpen: Boolean

    /**
     * Send the one statement in [builder] and read its rows through a server cursor, a page at a time (#41). What
     * the read took is given back when the cursor is closed.
     */
    fun openCursor(builder: CommandBuilder): SessionCursor

    /**
     * Keep one connection and one transaction from the next read until [commit] or [close]: Marten's
     * `BeginTransactionAsync`, which an exclusive fetch for writing calls so that the row lock it takes lasts until
     * the save (#8). Nothing changes where the lifetime already holds a transaction, its own or a caller's.
     */
    fun holdTransaction()

    /** Roll back and release whatever is held. */
    fun close()
}

/** How many rows a cursor reads from the server at a time. */
internal const val CURSOR_FETCH_SIZE = 256

/** An open cursor of a session: its rows, and what closing it gives back. Closing twice does nothing. */
internal class SessionCursor(private val cursor: RowCursor, private val release: (() -> Unit)?) : AutoCloseable {
    val rows: ResultSet get() = cursor.rows
    var isClosed = false
        private set

    /** Told when the cursor closes: the session forgets it. */
    var onClose: ((SessionCursor) -> Unit)? = null

    override fun close() {
        if (isClosed) return
        isClosed = true
        try {
            cursor.close()
        } finally {
            try {
                release?.invoke()
            } finally {
                onClose?.invoke(this)
            }
        }
    }
}

/**
 * The default, at read committed: Marten's `AutoClosingLifetime`. Nothing is held between calls. A read takes a
 * pooled connection in autocommit for one round trip; a save runs in a transaction of its own on a connection of its
 * own, and may be re-run by the store's write retry rules, on a new connection each time.
 *
 * An exclusive fetch for writing changes that until the next save or the close (#8): from that fetch on the session
 * holds one connection and one transaction, in which the stream's row stays locked, and its save is attempted once.
 */
internal class AutoClosingLifetime(private val store: DocumentStore, private val timeoutMillis: Long) : SessionLifetime {
    private var executor: BatchExecutor? = null

    /**
     * Set by [holdTransaction] and cleared by the save or the close that ends it: while it is, the session reads and
     * saves on that one connection, as a session at a higher isolation level does, and its save is attempted once.
     */
    private var held: HeldTransactionLifetime? = null

    override fun holdTransaction() {
        if (held == null) held = HeldTransactionLifetime(store, null, timeoutMillis)
    }

    override fun newBatch(): BatchedQuery {
        val batch = BatchedQuery(store.ownedTransactions, store.readPolicy, store.compositeCache)
        batch.commandTimeoutMillis = timeoutMillis
        batch.sqlLogger = store.sqlLogger
        batch.observer = store.options.observer
        return batch
    }

    override fun executeRead(batch: BatchedQuery) {
        val holding = held
        if (holding != null) holding.executeRead(batch) else batch.execute()
    }

    override fun commit(unitOfWork: UnitOfWork) {
        val holding = held
        if (holding != null) {
            // committed or failed, the held transaction is over, and the lock it kept with it
            held = null
            holding.commit(unitOfWork)
            return
        }
        val ex = executor ?: BatchExecutor(store.ownedTransactions, store.writePolicy).also {
            it.observer = store.options.observer
            it.commandTimeoutMillis = timeoutMillis
            it.answerKeeper = store.sequenceAnswers
            it.sqlLogger = store.sqlLogger
            executor = it
        }
        ex.execute(unitOfWork)
    }

    override fun afterCommit(action: Runnable) = action.run()

    override val transactionIsOpen: Boolean get() = held?.transactionIsOpen == true

    /**
     * On a connection of its own, with autocommit off for as long as the cursor is open: the driver reads a result
     * in pages only inside a transaction. The connection goes back when the cursor closes.
     */
    override fun openCursor(builder: CommandBuilder): SessionCursor {
        // in the held transaction when there is one: the cursor then ends with it
        held?.let { return it.openCursor(builder) }
        val dataSource = store.options.dataSource
        if (AmbientTransactionDetector.defaultDetector().transactionBoundTo(dataSource)) throw AmbientTransactionException()
        val connection = dataSource.connection
        try {
            connection.autoCommit = false
            val cursor = RowCursor.open(connection, builder, CURSOR_FETCH_SIZE, timeoutMillis, store.options.observer, store.sqlLogger)
            return SessionCursor(cursor) { giveBack(connection, null) }
        } catch (e: Throwable) {
            giveBack(connection, e)
            throw e
        }
    }

    private fun giveBack(connection: Connection, cause: Throwable?) {
        try {
            if (!connection.isClosed) {
                connection.rollback()
                connection.autoCommit = true
            }
        } catch (e: Throwable) {
            cause?.addSuppressed(e)
        }
        try {
            connection.close()
        } catch (e: Throwable) {
            if (cause == null) throw e else cause.addSuppressed(e)
        }
    }

    override fun close() {
        val holding = held ?: return
        held = null
        holding.close()
    }
}

/**
 * Repeatable read and serializable: Marten's `TransactionalConnection`. The session takes a connection at its first
 * read (or at its save, when it never read) and holds that transaction, and so its snapshot, until `saveChanges()` or
 * `close()`. A save is attempted once: re-running it would write decisions made on a snapshot that is gone (marten
 * #5528). After a save, committed or failed, the connection goes back and the next call starts a new transaction.
 */
internal class HeldTransactionLifetime(
    private val store: DocumentStore,
    /** Null leaves the connection at the level it came with: what a read-committed session's other work runs at. */
    private val isolation: IsolationLevel?,
    private val timeoutMillis: Long,
) : SessionLifetime {
    private var connection: Connection? = null

    /** The store's rules for what a failure means, and one attempt. */
    private val executor = BatchExecutor(HeldTransaction(), RetryPolicy(maxAttempts = 1, rules = store.writePolicy.rules)).also {
        it.observer = store.options.observer
        it.commandTimeoutMillis = timeoutMillis
        it.answerKeeper = store.sequenceAnswers
        it.sqlLogger = store.sqlLogger
    }

    private fun connection(): Connection {
        connection?.let { return it }
        val dataSource = store.options.dataSource
        if (AmbientTransactionDetector.defaultDetector().transactionBoundTo(dataSource)) throw AmbientTransactionException()
        val opened = dataSource.connection
        try {
            opened.autoCommit = false
            // the driver sends a statement of its own to set a level, so it is asked only when one was chosen
            if (isolation != null) opened.transactionIsolation = isolation.jdbcLevel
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

    /** It holds one already, from its first read. */
    override fun holdTransaction() {}

    override fun executeRead(batch: BatchedQuery) = batch.executeOn(connection())

    override fun commit(unitOfWork: UnitOfWork) {
        unitOfWork.build()
        try {
            // nothing to send is no command, and still ends the transaction
            if (unitOfWork.pageCount == 0) connection().commit() else executor.execute(unitOfWork)
        } catch (e: Throwable) {
            release(e)
            throw e
        }
        release(null)
    }

    /**
     * The session's own transaction as the executor's: a save writes into it and commits it, so the observer hears
     * a save that ends here, committed or refused at the COMMIT, as it hears one at read committed (#15).
     * [Phase.Acquire] is immediate when the session holds its connection already. Rolling back and giving the
     * connection back are [release]'s.
     */
    private inner class HeldTransaction : TransactionStrategy {
        override fun ownsTransaction(): Boolean = true

        override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R {
            val observer = ctx.observer
            ctx.phase = Phase.Acquire
            observer.phaseStarted(Phase.Acquire, attempt)
            val transaction = CallerOwnedTransaction(connection())
            val result = transaction.inTransaction(ctx, attempt, work)
            // reported before the phase moves, as OwnedTransactions does
            observer.phaseStarted(Phase.Commit, attempt)
            ctx.phase = Phase.Commit
            transaction.commit()
            ctx.phase = Phase.AfterCommit
            observer.phaseStarted(Phase.AfterCommit, attempt)
            return result
        }

        override fun <R> read(attempt: Int, work: ConnectionWork<R>): R = work.run(connection())

        override fun afterCommit(ctx: AttemptContext, action: Runnable): Unit =
            throw UnsupportedOperationException("a session runs its after-commit work once its save returned")
    }

    override fun afterCommit(action: Runnable) = action.run()

    override val transactionIsOpen: Boolean get() = connection != null

    /** The cursors open in the held transaction: they end with it. */
    private var cursors: ArrayList<SessionCursor>? = null

    /** In the session's transaction, so the rows are the snapshot's. The cursor ends when the transaction does. */
    override fun openCursor(builder: CommandBuilder): SessionCursor {
        val list = cursors ?: ArrayList<SessionCursor>().also { cursors = it }
        val cursor = SessionCursor(RowCursor.open(connection(), builder, CURSOR_FETCH_SIZE, timeoutMillis, store.options.observer, store.sqlLogger)) {}
        list.add(cursor)
        return cursor
    }

    override fun close() = release(null)

    /** Roll back what is open (a no-op after a commit) and give the connection back. Never replaces [cause]. */
    private fun release(cause: Throwable?) {
        cursors?.let { open ->
            cursors = null
            for (cursor in open) {
                try { cursor.close() } catch (e: Throwable) { cause?.addSuppressed(e) }
            }
        }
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
    /** The first save that failed in the attempt: the pipeline does not commit it, whatever the handler did with the exception. */
    var failure: Throwable? = null
        private set

    override fun saveFailed(e: Throwable) { if (failure == null) failure = e }

    override fun newBatch(): BatchedQuery {
        val batch = BatchedQuery(store.ownedTransactions, store.readPolicy, store.compositeCache)
        batch.commandTimeoutMillis = timeoutMillis
        batch.sqlLogger = store.sqlLogger
        batch.observer = store.options.observer
        return batch
    }

    /** The caller's transaction is the one held. */
    override fun holdTransaction() {}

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

    override val transactionIsOpen: Boolean get() = true

    /** On the attempt's connection, in its transaction. */
    override fun openCursor(builder: CommandBuilder): SessionCursor =
        SessionCursor(RowCursor.open(connection, builder, CURSOR_FETCH_SIZE, timeoutMillis, context.observer, store.sqlLogger), null)

    override fun close() {}
}

/**
 * A session in a transaction a framework manages, for as long as that transaction lasts ([JoinedSession]): every read
 * and every save goes through the [strategy], which finds the transaction's connection. It never commits, rolls back
 * or re-runs, and a save is attempted once.
 */
internal class JoinedLifetime(
    private val store: DocumentStore,
    private val strategy: TransactionStrategy,
    private val timeoutMillis: Long,
) : SessionLifetime {
    private val context = AttemptContext().also { it.reset(ownsTransaction = false) }

    /** How many saves the transaction has taken: a rollback to a savepoint asks whether one was sent since. */
    var saves = 0
        private set

    /** Why the transaction must not commit: the first save that failed in it. */
    var failure: Throwable? = null

    /** True for the save made at the end of the transaction, after which nothing is stored again. */
    var finalSave = false

    private var executor: BatchExecutor? = null

    override fun newBatch(): BatchedQuery {
        val batch = BatchedQuery(strategy, store.readPolicy, store.compositeCache)
        batch.commandTimeoutMillis = timeoutMillis
        batch.sqlLogger = store.sqlLogger
        batch.observer = store.options.observer
        return batch
    }

    /** The caller's transaction is the one held. */
    override fun holdTransaction() {}

    override fun executeRead(batch: BatchedQuery) = batch.execute()

    override fun commit(unitOfWork: UnitOfWork) {
        val ex = executor ?: BatchExecutor(strategy, store.writePolicy).also {
            it.observer = store.options.observer
            it.commandTimeoutMillis = timeoutMillis
            it.answerKeeper = store.sequenceAnswers
            it.sqlLogger = store.sqlLogger
            executor = it
        }
        ex.execute(unitOfWork)
        saves++
    }

    override fun saveFailed(e: Throwable) { if (failure == null) failure = e }

    override fun afterCommit(action: Runnable) = strategy.afterCommit(context, action)

    /** The framework ends it. */
    override val transactionIsOpen: Boolean get() = true

    /**
     * At once for a save in the middle of the transaction: the row holds the new version from here on, for this
     * transaction, and the next save of the same document has to name it. The last save waits for the commit.
     */
    override fun afterWrite(action: Runnable) = if (finalSave) afterCommit(action) else action.run()

    /** In the transaction, on its connection. The cursor ends with the transaction. */
    override fun openCursor(builder: CommandBuilder): SessionCursor {
        val cursor = strategy.read(1) { connection ->
            RowCursor.open(connection, builder, CURSOR_FETCH_SIZE, timeoutMillis, store.options.observer, store.sqlLogger)
        }
        return SessionCursor(cursor, null)
    }

    override fun close() {}
}
