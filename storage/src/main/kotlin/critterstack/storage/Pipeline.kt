package critterstack.storage

import critterstack.weasel.*

import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource

/** An event to append: its type name and JSON body. Serialisation choices are out of scope for the spike. */
class NewEvent(@JvmField val type: String, @JvmField val json: String)

/**
 * A decider: pure functions over an aggregate's state. Side effects happen only through the returned events, so the
 * pipeline may run [decide] any number of times.
 */
/** The default table a [Decider] snapshots into. */
val DEFAULT_SNAPSHOT_TABLE: Identifier = Identifier.of("mt_doc_target")

interface Decider<C, S> {
    fun streamId(command: C): UUID
    fun initial(): S
    fun evolve(state: S, type: String, json: String): S
    /** Throw a [DomainException] to refuse the command (deterministic: never re-run). */
    fun decide(command: C, state: S): List<NewEvent>
    /** JSON of the inline snapshot written in the same composite as the events, or null for none. */
    fun snapshot(state: S): String? = null
    /** Rebuild state from the snapshot document (inline-snapshot loading). Null if the decider cannot. */
    fun fromSnapshot(json: String): S? = null
    val snapshotTable: Identifier get() = DEFAULT_SNAPSHOT_TABLE
}

/** How a failed command is retried. */
enum class RerunMode {
    /** Re-run load -> decide -> append from a fresh read (spike 2's design). */
    Handler,
    /**
     * Marten's model: build the SQL once, then replay the BUILT batch on a new transaction. Kept for the #5528
     * negative control; with [RetryPolicy.unsafeReplayStaleSnapshot] it replays 40001 and loses updates.
     */
    BatchReplay,
}

/** Per-pipeline settings. */
data class PipelineOptions(
    val isolation: Int = Connection.TRANSACTION_READ_COMMITTED,
    /** `select version ... for update` at load (FetchForExclusiveWriting) instead of the optimistic check alone. */
    val exclusive: Boolean = false,
    /** Append with the loaded version as the expected version (MT003 on a mismatch). Off only for controls. */
    val optimistic: Boolean = true,
    /**
     * Decide from the inline snapshot document instead of folding events (document-style state, as Marten's
     * document sessions do). Used by the #5528 controls, where a stale replayed document write is then read by
     * every later command.
     */
    val stateFromSnapshot: Boolean = false,
    val rerun: RerunMode = RerunMode.Handler,
    /**
     * Q6 guard: an owned-mode command inside an active Spring transaction bound to the SAME DataSource would silently
     * run in a second transaction on a second connection. By default that fails fast; set this to allow it on purpose.
     */
    val allowAmbientTransaction: Boolean = false,
    /** Handler re-runs: conflicts under contention need more than the write policy's 4 attempts. */
    val maxAttempts: Int = 12,
    /** Back-off for conflicts: uniform random in [0, conflictBaseDelayMs * 2^(attempt-1)], capped at 50 ms. */
    val conflictBaseDelayMs: Long = 2,
)

/** What happened to one command. */
class CommandResult(@JvmField val version: Long, @JvmField val attempts: Int, @JvmField val events: Int)

/**
 * The aggregate handler workflow, owned mode (mode A): the pipeline opens, commits and retries its own transaction.
 *
 * One attempt = acquire a connection, begin, LOAD in one round trip (stream version [for update] + the stream's events,
 * as one composite), fold, decide, APPEND in one round trip (quick append with the expected version + inline snapshot
 * upsert), commit.
 *
 * Retry at the HANDLER level re-runs the whole attempt from a fresh read, so the decision is always made from current
 * state. That makes 40001 at Serializable and the optimistic version conflict safe to retry, which a batch replay
 * (Marten) must refuse. Unknown outcomes (a lost commit response) and deterministic errors are never re-run.
 */
class CommandPipeline(
    private val dataSource: DataSource,
    @JvmField val options: PipelineOptions = PipelineOptions(),
    @JvmField val rules: WriteRetryRules = WriteRetryRules.Default,
    private val cache: CompositeCache? = CompositeCache(),
) {
    /** Test hook at each phase boundary. */
    @JvmField var phaseHook: ((Phase, Int, Connection?) -> Unit)? = null

    /** Test hook: after load and decide, right before the append composite is sent. */
    @JvmField var beforeAppend: ((Int, Connection) -> Unit)? = null

    /**
     * Receives the appended events INSIDE the transaction, before the append composite is executed, with the unit of
     * work so it can add operations to the same composite (the Modulith publication fold-in). Runs on every attempt
     * that gets that far; only the committed attempt's effects survive.
     */
    fun interface EventSink { fun publish(stream: UUID, events: List<NewEvent>, firstVersion: Long, uow: UnitOfWork) }
    @JvmField var eventSink: EventSink? = null

    /** Test hook: every failed attempt, with its classification. */
    @JvmField var onAttemptFailed: ((Int, Throwable, Outcome) -> Unit)? = null

    /** Runs once per command, only after the attempt that committed (via [Transactions.afterCommit]). */
    @JvmField var afterCommitHook: ((UUID, List<NewEvent>) -> Unit)? = null

    /** Where the transaction comes from. Mode A is [OwnedTransactions]; the Spring module supplies modes B and C. */
    interface Transactions {
        /** False when someone else owns the transaction (mode C): then nothing is ever re-run. */
        val ownsTransaction: Boolean get() = true
        /** Run [body] in a transaction; set [AttemptContext.phase] as it goes (Acquire, Execute, Commit, AfterCommit). */
        fun <R> inTransaction(ctx: AttemptContext, attempt: Int, body: (Connection) -> R): R
        /** Run [action] once after the REAL commit of the current transaction, never after a rollback. */
        fun afterCommit(ctx: AttemptContext, action: Runnable)
    }

    /** Mode A: our own pool checkout, autocommit off, commit and rollback by us. */
    inner class OwnedTransactions : Transactions {
        override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, body: (Connection) -> R): R {
            if (!options.allowAmbientTransaction && AmbientSpring.transactionBoundTo(dataSource))
                throw AmbientTransactionException()
            ctx.afterCommitActions?.clear()
            ctx.phase = Phase.Acquire
            phaseHook?.invoke(Phase.Acquire, attempt, null)
            val conn = dataSource.connection
            try {
                ctx.phase = Phase.Begin
                conn.autoCommit = false
                if (options.isolation != Connection.TRANSACTION_READ_COMMITTED) conn.transactionIsolation = options.isolation
                ctx.phase = Phase.Execute
                val r = body(conn)
                phaseHook?.invoke(Phase.Commit, attempt, conn)
                ctx.phase = Phase.Commit
                conn.commit()
                ctx.phase = Phase.AfterCommit
                ctx.afterCommitActions?.let { actions -> for (a in actions) runCatching { a.run() }; actions.clear() }
                return r
            } catch (e: Throwable) {
                if (ctx.phase != Phase.AfterCommit) try { if (!conn.isClosed) conn.rollback() } catch (r: Throwable) { e.addSuppressed(r) }
                throw e
            } finally {
                try { conn.close() } catch (_: Exception) { }
            }
        }

        override fun afterCommit(ctx: AttemptContext, action: Runnable) {
            (ctx.afterCommitActions ?: ArrayList<Runnable>(2).also { ctx.afterCommitActions = it }).add(action)
        }
    }

    @JvmField var transactions: Transactions = OwnedTransactions()

    private val executor = BatchExecutor(dataSource)

    /** Handle one command. Thread-safe: every call has its own unit of work and context. */
    fun <C, S> handle(decider: Decider<C, S>, command: C): CommandResult {
        val ctx = AttemptContext()
        val tx = transactions
        ctx.reset(ownsTransaction = tx.ownsTransaction)
        val stream = decider.streamId(command)
        var built: UnitOfWork? = null // BatchReplay only: the batch built on attempt 1
        var appended = 0
        var attempt = 1
        while (true) {
            ctx.attempts = attempt
            ctx.sentWrites = false
            try {
                val version = tx.inTransaction(ctx, attempt) { conn ->
                    phaseHook?.invoke(Phase.Execute, attempt, conn)
                    val uow: UnitOfWork
                    if (options.rerun == RerunMode.BatchReplay && built != null) {
                        uow = built!!
                    } else {
                        val loaded = load(conn, decider, stream)
                        val events = decider.decide(command, loaded.state)
                        appended = events.size
                        if (events.isEmpty()) return@inTransaction loaded.version
                        uow = buildAppend(decider, stream, loaded, events)
                        eventSink?.publish(stream, events, loaded.version + 1, uow)
                        uow.build()
                        if (options.rerun == RerunMode.BatchReplay) built = uow
                        afterCommitHook?.let { hook -> tx.afterCommit(ctx) { hook(stream, events) } }
                    }
                    beforeAppend?.invoke(attempt, conn)
                    ctx.sentWrites = true
                    for (i in 0 until uow.pageCount) {
                        val page = uow.page(i)
                        if (page.containsTransactionControl) ctx.sqlMayCommit = true
                        executor.executePage(conn, page, uow.failures)
                    }
                    if (uow.failures.isNotEmpty()) throw if (uow.failures.size == 1) uow.failures[0] else AggregateFailureException(ArrayList(uow.failures))
                    val append = uow.operations.firstNotNullOfOrNull { it as? QuickAppendEvents }
                    val finalVersion = append?.let { it.versions[it.ids.count - 1] } ?: -1L
                    if (options.rerun == RerunMode.Handler) uow.reset() // after reading results: reset releases the rentals
                    finalVersion
                }
                built?.reset()
                return CommandResult(version, attempt, appended)
            } catch (e: Exception) {
                val o = classify(e, ctx)
                ctx.lastOutcome = o
                onAttemptFailed?.invoke(attempt, e, o)
                if (!shouldRerun(o, e, ctx, attempt)) { built?.reset(); throw e }
                pause(o, attempt)
                attempt++
            }
        }
    }

    /** The outcome of the last failed attempt on the calling thread is not kept; tests use the exception. */
    fun classify(e: Throwable, ctx: AttemptContext): Outcome {
        val acc = WriteRetryClassifier.Acc()
        acc.handlerLevel = options.rerun == RerunMode.Handler
        WriteRetryClassifier.walk(e, acc, 0)
        return WriteRetryClassifier.decide(acc, ctx.phase, rules, ctx.ownsTransaction && !ctx.sqlMayCommit).also {
            if (it == Outcome.DiedUncommitted && acc.sawTimeout) ctx.timeoutReplays++
        }
    }

    private fun shouldRerun(o: Outcome, e: Throwable, ctx: AttemptContext, attempt: Int): Boolean {
        if (!ctx.ownsTransaction) return false // mode C: the caller owns the transaction, and the retry
        if (attempt >= options.maxAttempts) return false
        if (o == Outcome.DiedUncommitted && ctx.timeoutReplays > rules.maxTimeoutReplays) return false
        return when (o) {
            Outcome.Conflict, Outcome.NotStarted, Outcome.RolledBack, Outcome.DiedUncommitted -> true
            Outcome.StaleSnapshot -> options.rerun == RerunMode.BatchReplay && unsafeReplay
            else -> false
        }
    }

    /** Negative-control switch: replay the built batch on 40001 (Marten #5528). */
    @JvmField var unsafeReplay = false

    private fun pause(o: Outcome, attempt: Int) {
        val ms = if (o == Outcome.Conflict || o == Outcome.StaleSnapshot)
            java.util.concurrent.ThreadLocalRandom.current().nextLong(0, minOf(50L, options.conflictBaseDelayMs shl (attempt - 1)) + 1)
        else 50L shl (attempt - 1).coerceAtMost(3)
        if (ms > 0) Thread.sleep(ms)
    }

    class Loaded<S>(@JvmField val version: Long, @JvmField val state: S)

    /** Stream version [for update] and its events: ONE composite, ONE round trip. */
    fun <C, S> load(conn: Connection, decider: Decider<C, S>, stream: UUID): Loaded<S> {
        val b = CommandBuilder()
        b.append("select version from mt_streams where id = ").appendParameter(stream)
        if (options.exclusive) b.append(" for update")
        b.startNewCommand()
        if (options.stateFromSnapshot) {
            b.append("select data::text from ").appendIdentifier(decider.snapshotTable).append(" where id = ").appendParameter(stream)
        } else {
            b.append("select type, data::text from mt_events where stream_id = ").appendParameter(stream).append(" order by version")
        }
        conn.prepareStatement(b.compose(cache)).use { ps ->
            b.bind(ps)
            check(ps.execute())
            val version = ps.resultSet.use { rs: ResultSet -> if (rs.next()) rs.getLong(1) else 0L }
            check(ps.moreResults)
            var state = decider.initial()
            ps.resultSet.use { rs ->
                if (options.stateFromSnapshot) {
                    if (rs.next()) state = decider.fromSnapshot(rs.getString(1)) ?: state
                } else {
                    while (rs.next()) state = decider.evolve(state, rs.getString(1), rs.getString(2))
                }
            }
            return Loaded(version, state)
        }
    }

    private fun <C, S> buildAppend(decider: Decider<C, S>, stream: UUID, loaded: Loaded<S>, events: List<NewEvent>): UnitOfWork {
        val uow = UnitOfWork(cache = cache)
        val r = uow.rentals
        val n = events.size
        val ids = r.rentUuids(n); val types = r.rentStrings(n); val bodies = r.rentStrings(n); val ts = r.rentLongs(n)
        val now = System.currentTimeMillis()
        for (i in 0 until n) { ids[i] = UUID.randomUUID(); types[i] = events[i].type; bodies[i] = events[i].json; ts[i] = now }
        uow.add(QuickAppendEvents(stream, ids, types, bodies, ts, if (options.optimistic) loaded.version else null))
        var state = loaded.state
        for (ev in events) state = decider.evolve(state, ev.type, ev.json)
        decider.snapshot(state)?.let { uow.add(UpsertDocument(decider.snapshotTable, stream, it, UUID.randomUUID())) }
        return uow
    }
}

/** Q6: an owned-mode command was called inside an active Spring transaction on the same DataSource. */
class AmbientTransactionException : IllegalStateException(
    "An owned-mode command ran inside an active Spring transaction on the same DataSource. It would commit on a " +
        "second connection, independently of the caller's transaction. Opt in to one of: join the caller's transaction " +
        "(mode C, JoinedTransactions), or let the pipeline start the Spring transaction (mode B), or set " +
        "PipelineOptions.allowAmbientTransaction = true to run independently on purpose.")

/**
 * Detects a Spring transaction bound to a DataSource WITHOUT a compile-time dependency on Spring: two MethodHandles
 * resolved once, null when Spring is not on the classpath. Spring binds the transaction's ConnectionHolder keyed by
 * the DataSource (unwrapping proxies), so `getResource(ds)` is exactly "is a transaction using this DataSource".
 */
object AmbientSpring {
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

    val springPresent: Boolean get() = getResource != null

    fun transactionBoundTo(ds: DataSource): Boolean {
        val gr = getResource ?: return false
        if (!(actualTransactionActive!!.invoke() as Boolean)) return false
        return gr.invoke(ds as Any) != null
    }
}
