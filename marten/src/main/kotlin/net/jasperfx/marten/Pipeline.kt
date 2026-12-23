package net.jasperfx.marten

import net.jasperfx.weasel.*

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

/**
 * Per-pipeline settings. Immutable; built with [builder] (Java and Kotlin alike) or copied and changed with [toBuilder].
 *
 * Binary compatibility (#10): a new setting is a new [Builder] member and a new property here, never a new constructor
 * or method parameter, so a caller compiled against an older version keeps working without a rebuild.
 */
class PipelineOptions private constructor(b: Builder) {
    /** A `java.sql.Connection.TRANSACTION_*` level. READ COMMITTED (PostgreSQL's default) sends nothing. */
    val isolation: Int = b.isolation
    /** `select version ... for update` at load (FetchForExclusiveWriting) instead of the optimistic check alone. */
    val exclusive: Boolean = b.exclusive
    /** Append with the loaded version as the expected version (MT003 on a mismatch). Off only for controls. */
    val optimistic: Boolean = b.optimistic
    /**
     * Decide from the inline snapshot document instead of folding events (document-style state, as Marten's
     * document sessions do). Used by the #5528 controls, where a stale replayed document write is then read by
     * every later command.
     */
    val stateFromSnapshot: Boolean = b.stateFromSnapshot
    val rerun: RerunMode = b.rerun
    /**
     * Q6 guard: an owned-mode command inside an active Spring transaction bound to the SAME DataSource would silently
     * run in a second transaction on a second connection. By default that fails fast; set this to allow it on purpose.
     */
    val allowAmbientTransaction: Boolean = b.allowAmbientTransaction
    /** Handler re-runs: conflicts under contention need more than the write policy's 4 attempts. */
    val maxAttempts: Int = b.maxAttempts
    /** Back-off for conflicts: uniform random in [0, conflictBaseDelayMs * 2^(attempt-1)], capped at 50 ms. */
    val conflictBaseDelayMs: Long = b.conflictBaseDelayMs
    /** Re-run the handler after an optimistic version conflict (#32). On by default; off, a conflict fails the command. */
    val rerunOnConflict: Boolean = b.rerunOnConflict

    /** A builder holding this object's settings. */
    fun toBuilder(): Builder = Builder()
        .isolation(isolation).exclusive(exclusive).optimistic(optimistic).stateFromSnapshot(stateFromSnapshot)
        .rerun(rerun).allowAmbientTransaction(allowAmbientTransaction).maxAttempts(maxAttempts)
        .conflictBaseDelayMs(conflictBaseDelayMs).rerunOnConflict(rerunOnConflict)

    override fun toString(): String =
        "PipelineOptions(isolation=$isolation, exclusive=$exclusive, optimistic=$optimistic, stateFromSnapshot=$stateFromSnapshot, " +
            "rerun=$rerun, allowAmbientTransaction=$allowAmbientTransaction, maxAttempts=$maxAttempts, conflictBaseDelayMs=$conflictBaseDelayMs, " +
            "rerunOnConflict=$rerunOnConflict)"

    /** Every setting starts at its default; [build] may be called more than once. */
    class Builder {
        internal var isolation: Int = Connection.TRANSACTION_READ_COMMITTED
        internal var exclusive: Boolean = false
        internal var optimistic: Boolean = true
        internal var stateFromSnapshot: Boolean = false
        internal var rerun: RerunMode = RerunMode.Handler
        internal var allowAmbientTransaction: Boolean = false
        internal var maxAttempts: Int = 12
        internal var conflictBaseDelayMs: Long = 2
        internal var rerunOnConflict: Boolean = true

        fun isolation(value: Int): Builder { isolation = value; return this }
        fun exclusive(value: Boolean): Builder { exclusive = value; return this }
        fun optimistic(value: Boolean): Builder { optimistic = value; return this }
        fun stateFromSnapshot(value: Boolean): Builder { stateFromSnapshot = value; return this }
        fun rerun(value: RerunMode): Builder { rerun = value; return this }
        fun allowAmbientTransaction(value: Boolean): Builder { allowAmbientTransaction = value; return this }
        fun maxAttempts(value: Int): Builder { require(value >= 1) { "maxAttempts must be at least 1" }; maxAttempts = value; return this }
        fun conflictBaseDelayMs(value: Long): Builder { require(value >= 0) { "conflictBaseDelayMs must not be negative" }; conflictBaseDelayMs = value; return this }
        fun rerunOnConflict(value: Boolean): Builder { rerunOnConflict = value; return this }
        fun build(): PipelineOptions = PipelineOptions(this)
    }

    companion object {
        /** Every setting at its default. */
        @JvmField val DEFAULTS: PipelineOptions = Builder().build()

        @JvmStatic fun builder(): Builder = Builder()
    }
}

/** What happened to one command. */
class CommandResult(@JvmField val version: Long, @JvmField val attempts: Int, @JvmField val events: Int)

/**
 * The aggregate handler workflow. By default the pipeline owns its transaction (mode A, [OwnedTransactions]): it
 * opens, commits and retries its own. A [TransactionStrategy] changes where the transaction comes from (#10): the
 * Spring module's spring-started (B) and joined (C) strategies, a [CallerOwnedTransaction], or any custom one.
 *
 * One attempt = acquire a connection, begin, LOAD in one round trip (stream version [for update] + the stream's events,
 * as one composite), fold, decide, APPEND in one round trip (quick append with the expected version + inline snapshot
 * upsert), commit.
 *
 * Retry at the HANDLER level re-runs the whole attempt from a fresh read, so the decision is always made from current
 * state. That makes 40001 at Serializable and the optimistic version conflict safe to retry, which a batch replay
 * (Marten) must refuse. Unknown outcomes (a lost commit response) and deterministic errors are never re-run, and
 * nothing is re-run under a strategy that does not own its transaction.
 *
 * Built with [builder] (Java and Kotlin alike), or the two constructors for the common cases. A singleton: one per
 * store, shared by every thread.
 */
class CommandPipeline private constructor(b: Builder) {
    /** Owned transactions on [dataSource] with every default. */
    constructor(dataSource: DataSource) : this(Builder(dataSource))

    /** Owned transactions on [dataSource] with [options]. */
    constructor(dataSource: DataSource, options: PipelineOptions) : this(Builder(dataSource).options(options))

    private val dataSource: DataSource = b.dataSource
    @JvmField val options: PipelineOptions = b.options
    @JvmField val rules: WriteRetryRules = b.rules
    private val cache: CompositeCache? = if (b.cacheSet) b.cache else CompositeCache()

    /** Where the transaction comes from. Mutable for tests; configure it through [Builder.transactionStrategy]. */
    @JvmField var transactions: TransactionStrategy = b.strategy
        ?: OwnedTransactions(dataSource, options.isolation,
            if (options.allowAmbientTransaction) AmbientTransactionDetector.NONE else b.ambient ?: AmbientTransactionDetector.defaultDetector())

    /** Told about every command (#10). [StoreObserver.NONE] by default. Mutable for tests. */
    @JvmField var observer: StoreObserver = b.observer

    /**
     * Receives the appended events INSIDE the transaction, before the append composite is executed, with the unit of
     * work so it can add operations to the same composite (the Modulith publication fold-in). Runs on every attempt
     * that gets that far; only the committed attempt's effects survive.
     */
    fun interface EventSink { fun publish(stream: UUID, events: List<NewEvent>, firstVersion: Long, uow: UnitOfWork) }
    @JvmField var eventSink: EventSink? = b.eventSink

    /** Test hook: runs after load and decide, right before the append composite is sent, with the attempt's connection. */
    fun interface AttemptHook {
        @Throws(Exception::class)
        fun run(attempt: Int, connection: Connection)
    }
    @JvmField var beforeAppend: AttemptHook? = null

    /**
     * Shared by every thread, and used only for [BatchExecutor.executePage], which keeps no state of its own (#18): each
     * page dispatches its results through its own holder. Everything else a command needs is per call: the attempt
     * context, the unit of work (and its pages), the loaded state.
     */
    private val executor = BatchExecutor(dataSource)

    /**
     * Configures a [CommandPipeline]. Every setting has a default; future settings are new members here, never new
     * constructor parameters (#10, binary compatibility).
     */
    class Builder(internal val dataSource: DataSource) {
        internal var options: PipelineOptions = PipelineOptions.DEFAULTS
        internal var rules: WriteRetryRules = WriteRetryRules.Default
        internal var cache: CompositeCache? = null
        internal var cacheSet = false
        internal var strategy: TransactionStrategy? = null
        internal var ambient: AmbientTransactionDetector? = null
        internal var observer: StoreObserver = StoreObserver.NONE
        internal var eventSink: EventSink? = null

        fun options(value: PipelineOptions): Builder { options = value; return this }
        fun rules(value: WriteRetryRules): Builder { rules = value; return this }
        /** The composite cache, or null for none. A new cache by default. */
        fun cache(value: CompositeCache?): Builder { cache = value; cacheSet = true; return this }
        /** Where transactions come from. [OwnedTransactions] (mode A) on the data source by default. */
        fun transactionStrategy(value: TransactionStrategy): Builder { strategy = value; return this }
        /**
         * The default owned strategy's guard against an ambient framework transaction ([AmbientSpring] by default).
         * Ignored with an explicit [transactionStrategy], and when [PipelineOptions.allowAmbientTransaction] is on.
         */
        fun ambientTransactionDetector(value: AmbientTransactionDetector): Builder { ambient = value; return this }
        fun observer(value: StoreObserver): Builder { observer = value; return this }
        fun eventSink(value: EventSink?): Builder { eventSink = value; return this }
        fun build(): CommandPipeline = CommandPipeline(this)
    }

    companion object {
        @JvmStatic fun builder(dataSource: DataSource): Builder = Builder(dataSource)
    }

    /** Handle one command. Thread-safe: every call has its own unit of work and context. */
    fun <C, S> handle(decider: Decider<C, S>, command: C): CommandResult = handle(decider, command, transactions)

    /**
     * Handle one command in [strategy]'s transaction instead of the configured one: a [CallerOwnedTransaction] on the
     * caller's own JDBC connection, say. A strategy that does not own its transaction gets exactly one attempt.
     */
    fun <C, S> handle(decider: Decider<C, S>, command: C, strategy: TransactionStrategy): CommandResult {
        val ctx = AttemptContext()
        val tx = strategy
        val obs = observer
        val owns = tx.ownsTransaction()
        ctx.reset(ownsTransaction = owns)
        ctx.observer = obs
        ctx.kind = CommandKind.Command
        val started = if (obs === StoreObserver.NONE) 0L else System.nanoTime()
        obs.commandStarted(CommandKind.Command)
        val stream = decider.streamId(command)
        var built: UnitOfWork? = null // BatchReplay only: the batch built on attempt 1
        var appended = 0
        var attempt = 1
        while (true) {
            ctx.attempts = attempt
            ctx.sentWrites = false
            try {
                val current = attempt
                val version = tx.inTransaction(ctx, attempt, ConnectionWork { conn ->
                    val uow: UnitOfWork
                    if (options.rerun == RerunMode.BatchReplay && built != null) {
                        uow = built!!
                    } else {
                        val loaded = load(conn, decider, stream)
                        val events = decider.decide(command, loaded.state)
                        appended = events.size
                        if (events.isEmpty()) return@ConnectionWork loaded.version
                        uow = buildAppend(decider, stream, loaded, events)
                        eventSink?.publish(stream, events, loaded.version + 1, uow)
                        uow.build()
                        if (options.rerun == RerunMode.BatchReplay) built = uow
                    }
                    beforeAppend?.run(current, conn)
                    ctx.sentWrites = true
                    for (i in 0 until uow.pageCount) {
                        val page = uow.page(i)
                        if (page.containsTransactionControl) ctx.sqlMayCommit = true
                        executor.executePage(conn, page, uow.failures)
                    }
                    if (uow.failures.isNotEmpty()) throw if (uow.failures.size == 1) uow.failures[0] else AggregateFailureException(ArrayList(uow.failures))
                    ctx.observer.flushed(CommandKind.Command, uow.pageCount, uow.operations.size)
                    val append = uow.operations.firstNotNullOfOrNull { it as? QuickAppendEvents }
                    val finalVersion = append?.let { it.versions[it.ids.count - 1] } ?: -1L
                    if (options.rerun == RerunMode.Handler) uow.reset() // after reading results: reset releases the rentals
                    finalVersion
                })
                built?.reset()
                if (obs !== StoreObserver.NONE) {
                    // Owned: returning means committed. Otherwise the caller commits later, or rolls back.
                    if (owns) obs.committed(CommandKind.Command, current, System.nanoTime() - started)
                    else tx.afterCommit(ctx) { obs.committed(CommandKind.Command, current, System.nanoTime() - started) }
                }
                return CommandResult(version, attempt, appended)
            } catch (e: Exception) {
                val o = classify(e, ctx)
                ctx.lastOutcome = o
                obs.attemptFailed(CommandKind.Command, attempt, o, e)
                if (!shouldRerun(o, e, ctx, attempt)) {
                    built?.reset()
                    obs.commandFailed(CommandKind.Command, attempt, o, e)
                    throw e
                }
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
            Outcome.Conflict -> options.rerunOnConflict
            Outcome.NotStarted, Outcome.RolledBack, Outcome.DiedUncommitted -> true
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
