package critterstack.weasel

import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import javax.sql.DataSource

/** Paging limits (baseline §2.2, jvm_options §1(g)). */
data class PagingOptions(
    /** Marten's `UpdateBatchSize`. */
    val maxOperations: Int = 500,
    /** pgJDBC checks the WHOLE composite against 65,535; leave headroom like Weasel's 60,000. */
    val maxParameters: Int = 60_000,
    /** Request-size cap, so a huge composite cannot sit behind pgJDBC's deadlock heuristic (#194). */
    val maxRequestBytes: Long = 4L * 1024 * 1024,
    /**
     * Move row-returning statements after the others. OFF by default: Marten's operation order can be semantic
     * (stream locks first, #6083; FK order), so this is only safe when operations are independent.
     */
    val rowReturningLast: Boolean = false,
)

/** One composite: a builder, the operations it holds, and which statement each operation ends at. */
class OperationPage internal constructor(@JvmField val builder: CommandBuilder) {
    internal val operations = ArrayList<StorageOperation>()
    internal var lastStatement = IntArray(16)
    var sql: String = ""; internal set

    /**
     * True when the composite text contains COMMIT/END/PREPARE TRANSACTION. A page that can commit by itself is never
     * eligible for the "died before commit() was called" retry.
     */
    var containsTransactionControl = false; internal set
    val statementCount: Int get() = builder.statementCount
    val operationCount: Int get() = operations.size

    internal fun add(op: StorageOperation) {
        if (operations.size == lastStatement.size) lastStatement = lastStatement.copyOf(lastStatement.size * 2)
        lastStatement[operations.size] = builder.statementCount - 1
        operations.add(op)
    }

    /** The operation that wrote statement [s]. */
    fun ownerOf(s: Int): Int {
        for (k in operations.indices) if (lastStatement[k] >= s) return k
        return -1
    }

    fun firstStatementOf(k: Int): Int = if (k == 0) 0 else lastStatement[k - 1] + 1

    internal fun reset() { builder.reset(); operations.clear(); sql = "" }
}

/**
 * A unit of work: operations built into pages ONCE (Marten's `UpdateBatch.BuildPages` + `OperationPage` ctor), then
 * executed as many times as the retry policy allows. Owns its pooled rentals and releases them once (#5262).
 * Reusable across saveChanges calls through [reset], so a session allocates its pages and builders once.
 */
class UnitOfWork(val paging: PagingOptions = PagingOptions(), val cache: CompositeCache? = null) {
    val rentals = ArrayRentals()
    private val pagePool = ArrayList<OperationPage>()
    private var pageCountField = 0
    private val ops = ArrayList<StorageOperation>()
    private var built = false

    /** Reused per attempt, cleared at the start of each one (#5585). A thrown aggregate copies it. */
    /** Failures collected across pages by [BatchExecutor.executePage]; public because storage's pipeline drives pages itself. */
    val failures = ArrayList<Throwable>(4)

    /** Allocates a view; use [pageCount] and [page] on hot paths. */
    val pages: List<OperationPage> get() = pagePool.subList(0, pageCount)
    val pageCount: Int get() = pageCountField
    fun page(i: Int): OperationPage = pagePool[i]

    fun add(op: StorageOperation): UnitOfWork { check(!built) { "already built" }; ops.add(op); return this }
    val operations: List<StorageOperation> get() = ops

    fun build() {
        if (built) return
        built = true
        if (ops.isEmpty()) return
        if (paging.rowReturningLast) {
            for (op in ops) if (!op.returnsRows) place(op)
            for (op in ops) if (op.returnsRows) place(op)
        } else {
            for (i in ops.indices) place(ops[i])
        }
        for (i in 0 until pageCountField) {
            val p = pagePool[i]
            val composite = p.builder.composeEntry(cache)
            p.sql = composite.sql
            p.containsTransactionControl = composite.containsTransactionControl
        }
    }

    private fun current(): OperationPage {
        if (pageCountField == 0) newPage()
        return pagePool[pageCountField - 1]
    }

    private fun newPage(): OperationPage {
        if (pageCountField == pagePool.size) pagePool.add(OperationPage(CommandBuilder()))
        val p = pagePool[pageCountField++]
        p.reset()
        return p
    }

    private fun place(op: StorageOperation) {
        var page = current()
        if (page.operationCount >= paging.maxOperations) page = newPage()
        page.builder.mark()
        page.builder.startNewCommand()
        op.configureCommand(page.builder)
        if (page.operationCount > 0 && overflows(page.builder)) {
            page.builder.rewindToMark()
            page = newPage()
            page.builder.startNewCommand()
            op.configureCommand(page.builder)
        }
        val own = page.builder.totalParameterCount - page.builder.markedParameterCount
        if (own > CommandBuilder.MAX_PARAMETERS)
            throw IllegalStateException("one operation binds $own parameters, over pgJDBC's 65,535")
        page.add(op)
    }

    private fun overflows(b: CommandBuilder) =
        b.totalParameterCount > paging.maxParameters || b.estimatedBytes + b.sqlLength > paging.maxRequestBytes

    /** Release rentals exactly once, after the unit of work (success or failure), and make the object reusable. */
    fun reset() {
        rentals.releaseAll()
        for (i in 0 until pageCountField) pagePool[i].reset()
        pageCountField = 0
        ops.clear()
        failures.clear()
        built = false
    }
}

/** Marten's `ITransactionParticipant`: before-commit may run once per attempt; after-commit once, after COMMIT (#5603). */
interface TransactionParticipant {
    fun beforeCommit(connection: Connection) {}
    fun afterCommit() {}
}

/**
 * Executes units of work. Owned lifetime (Marten's `AutoClosingLifetime`): each attempt takes a NEW connection from the
 * pool and a NEW transaction, re-sends the SAME built pages with a NEW failure list, and returns the connection.
 */
class BatchExecutor(
    private val dataSource: DataSource,
    @JvmField var policy: RetryPolicy = RetryPolicy(),
    private val isolation: Int = Connection.TRANSACTION_READ_COMMITTED,
) {
    private val result = StatementResult()
    private val ctx = AttemptContext()

    /** For tests: how many attempts the last [execute] made, and how it classified the last failure. */
    val lastAttempts: Int get() = ctx.attempts
    val lastOutcome: Outcome? get() = ctx.lastOutcome

    /** Benchmark hook: roll back instead of committing, so a benchmark can replay identical units of work. */
    @JvmField var rollbackInsteadOfCommit = false

    /** Test hook, called at each phase boundary of each attempt. */
    @JvmField var phaseHook: ((Phase, Int, Connection?) -> Unit)? = null

    fun execute(uow: UnitOfWork, participants: List<TransactionParticipant> = emptyList()) {
        uow.build()
        if (uow.pageCount == 0) return
        // #5528: RepeatableRead and above are attempted once.
        val p = if (isolation >= Connection.TRANSACTION_REPEATABLE_READ) RetryPolicy.Once else policy
        ctx.reset(ownsTransaction = true)
        p.runWrite(ctx) { attempt -> executeAttempt(uow, participants, attempt) }
        for (i in participants.indices) participants[i].afterCommit()
    }

    private fun executeAttempt(uow: UnitOfWork, participants: List<TransactionParticipant>, attempt: Int) {
        ctx.phase = Phase.Acquire
        phaseHook?.invoke(Phase.Acquire, attempt, null)
        val conn = dataSource.connection
        try {
            ctx.phase = Phase.Begin
            conn.autoCommit = false
            if (isolation != Connection.TRANSACTION_READ_COMMITTED) conn.transactionIsolation = isolation
            phaseHook?.invoke(Phase.Begin, attempt, conn)
            ctx.phase = Phase.Execute
            val failures = uow.failures
            failures.clear()
            for (i in 0 until uow.pageCount) {
                val page = uow.page(i)
                if (page.containsTransactionControl) ctx.sqlMayCommit = true
                phaseHook?.invoke(Phase.Execute, attempt, conn)
                executePage(conn, page, failures)
            }
            if (failures.isNotEmpty()) throw if (failures.size == 1) failures[0] else AggregateFailureException(ArrayList(failures))
            for (i in participants.indices) participants[i].beforeCommit(conn)
            phaseHook?.invoke(Phase.Commit, attempt, conn)
            ctx.phase = Phase.Commit
            if (rollbackInsteadOfCommit) conn.rollback() else conn.commit()
            ctx.phase = Phase.AfterCommit
        } catch (e: Throwable) {
            if (ctx.phase != Phase.AfterCommit) rollbackQuietly(conn, e)
            throw e
        } finally {
            try { conn.close() } catch (_: SQLException) { }
        }
    }

    /** Executes one page on [conn] (no retry, no transaction handling); storage's handler pipeline drives this. */
    fun executePage(conn: Connection, page: OperationPage, failures: MutableList<Throwable>) {
        conn.prepareStatement(page.sql).use { ps ->
            page.builder.bind(ps)
            val first = try {
                ps.execute()
            } catch (e: SQLException) {
                throw Translation.translate(page, e)
            }
            dispatch(ps, page, first, failures)
        }
    }

    /** Walk results strictly in statement order, one callback per statement, each with its OWN count. */
    internal fun dispatch(ps: PreparedStatement, page: OperationPage, firstIsResultSet: Boolean, failures: MutableList<Throwable>) {
        var isRs = firstIsResultSet
        val r = result
        val ops = page.operations
        var k = 0
        for (s in 0 until page.statementCount) {
            while (page.lastStatement[k] < s) k++
            val op = ops[k]
            if (isRs) {
                r.resultSet = ps.resultSet; r.updateCount = -1
            } else {
                val c = ps.largeUpdateCount
                if (c == -1L) throw CommandException("statement $s of ${page.statementCount} returned no result", null, page.sql, s)
                r.resultSet = null; r.updateCount = c
            }
            r.statementIndex = s
            r.localIndex = s - page.firstStatementOf(k)
            try {
                op.postprocess(r, failures)
            } catch (e: SQLException) {
                throw Translation.wrap(page, e, s)
            } finally {
                r.resultSet = null
            }
            isRs = ps.moreResults
        }
        if (isRs || ps.largeUpdateCount != -1L)
            throw CommandException("more results than the ${page.statementCount} statements written", null, page.sql)
    }

    /**
     * Caller-owned transaction (Marten's `ExternalTransaction` / a caller-supplied connection): ONE attempt, never
     * rolled back by the library (statement 20). The first failure is recorded so a later 25P02 reports it (#5583).
     */
    fun executeOn(tx: CallerOwnedTransaction, uow: UnitOfWork) {
        uow.build()
        ctx.reset(ownsTransaction = false)
        tx.assertUsable()
        try {
            policy.runWrite(ctx) { _ ->
                ctx.phase = Phase.Execute
                val failures = uow.failures
                failures.clear()
                for (i in 0 until uow.pageCount) executePage(tx.connection, uow.page(i), failures)
                if (failures.isNotEmpty()) throw if (failures.size == 1) failures[0] else AggregateFailureException(ArrayList(failures))
            }
        } catch (e: Throwable) {
            throw tx.noteFailure(e)
        }
    }

    private fun rollbackQuietly(conn: Connection, cause: Throwable) {
        // #5688/#6074: a failed rollback (e.g. on a broken connection) must never replace the cause.
        try {
            if (!conn.isClosed) conn.rollback()
        } catch (r: Throwable) {
            cause.addSuppressed(r)
        }
    }
}

/** A transaction the caller owns. The library never rolls it back and never substitutes its connection. */
class CallerOwnedTransaction(val connection: Connection) {
    var firstFailure: Throwable? = null; private set

    init { connection.autoCommit = false }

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

internal object TransactionControl {
    private val WORDS = arrayOf("commit", "end", "prepare", "rollback")

    /**
     * Conservative: any of the words at a word boundary (parameters are never in the text). One pass, checking a word
     * only where its first letter appears. Runs once per shape when a CompositeCache is used.
     */
    fun scan(sql: String): Boolean {
        val n = sql.length
        var i = 0
        while (i < n) {
            val c = sql[i].code or 0x20 // ASCII lower-case
            if (c == 'c'.code || c == 'e'.code || c == 'p'.code || c == 'r'.code) {
                val before = if (i == 0) ' ' else sql[i - 1]
                if (!before.isLetterOrDigit() && before != '_') {
                    for (w in WORDS) {
                        if (w[0].code == c && sql.regionMatches(i, w, 0, w.length, ignoreCase = true)) {
                            val after = if (i + w.length >= n) ' ' else sql[i + w.length]
                            if (!after.isLetterOrDigit() && after != '_') return true
                        }
                    }
                }
            }
            i++
        }
        return false
    }
}

/** Exception translation, inside the retried block (statement 21). */
object Translation {
    /** Attribute a failure from `execute()` to an operation, offer it to that operation only, then built-ins. */
    fun translate(page: OperationPage, e: SQLException): Throwable {
        val idx = Attribution.statementIndexOf(page, e)
        if (e is PSQLException && idx >= 0) {
            val op = page.operations[page.ownerOf(idx)]
            op.transform(e)?.let { return it }
        }
        return builtIns(page, e, idx)
    }

    fun wrap(page: OperationPage, e: SQLException, statementIndex: Int): Throwable = builtIns(page, e, statementIndex)

    private fun builtIns(page: OperationPage, e: SQLException, idx: Int): Throwable {
        if (e.sqlState == SqlStates.SERIALIZATION_FAILURE) return ConcurrentUpdateException("40001 serialization failure", e)
        return CommandException(e.message ?: "command failed", e, page.sql, idx)
    }
}

/**
 * Q2, public-API attribution: pgJDBC drops the results of the statements before the failure and does not say which
 * sub-statement failed, so the only evidence is the ServerErrorMessage (table, constraint, routine, where). Unique
 * match = attributed; zero or several = -1 (unattributed, and offered to nobody, as Marten does once attribution fails).
 */
object Attribution {
    fun statementIndexOf(page: OperationPage, e: SQLException, useValues: Boolean = true): Int {
        val sem = (e as? PSQLException)?.serverErrorMessage ?: return -1
        val byTable = unique(page, sem) { op -> op.couldHaveRaised(sem) }
        if (byTable != AMBIGUOUS || !useValues) return if (byTable < 0) -1 else page.firstStatementOf(byTable)
        val byValue = unique(page, sem) { op -> op.identifies(sem) }
        return if (byValue < 0) -1 else page.firstStatementOf(byValue)
    }

    private const val NONE = -1
    private const val AMBIGUOUS = -2

    private inline fun unique(page: OperationPage, sem: org.postgresql.util.ServerErrorMessage, test: (StorageOperation) -> Boolean): Int {
        var found = NONE
        val ops = page.operations
        for (k in ops.indices) {
            if (test(ops[k])) {
                if (found >= 0) return AMBIGUOUS
                found = k
            }
        }
        return found
    }
}
