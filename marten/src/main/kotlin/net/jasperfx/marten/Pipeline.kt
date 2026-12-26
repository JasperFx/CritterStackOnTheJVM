package net.jasperfx.marten

import net.jasperfx.events.StreamAction
import net.jasperfx.marten.events.EventStorage
import net.jasperfx.marten.sessions.Capture
import net.jasperfx.marten.sessions.SessionEvents
import net.jasperfx.marten.sessions.SessionImpl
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
 * A command handler that is given the session, Wolverine-style: it reads and queues its work on [DocumentSession],
 * and the pipeline saves it, in the transaction of the attempt. It may run any number of times, so its side effects
 * must go through the session.
 */
fun interface SessionHandler<C, R> {
    @Throws(Exception::class)
    fun handle(command: C, session: DocumentSession): R
}

/**
 * The aggregate handler workflow of a [DocumentStore], on a session (#33). By default the pipeline owns its
 * transaction (mode A, [OwnedTransactions]): it opens, commits and retries its own. A [TransactionStrategy] changes
 * where the transaction comes from (#10): the Spring module's spring-started (B) and joined (C) strategies, a
 * [CallerOwnedTransaction], or any custom one.
 *
 * One attempt = acquire a connection, begin, open a session bound to that connection, LOAD in one round trip (stream
 * version [for update] + the stream's events, one composite through the session's batch), fold, decide, queue the
 * append and the inline snapshot on the session, and `saveChanges()`: one composite, one round trip. Then commit.
 *
 * The load and the append are the event store's own (#8): the statements `fetchForWriting` reads a stream with, and
 * the one append statement of `session.events`, on the store's `mt_quick_append_events`. A decider's events are
 * JSON already, and are written as they are under the type names the decider gives them; a refused append is the
 * event store's `EventStreamUnexpectedMaxEventIdException`, or `ExistingStreamIdCollisionException` when the
 * stream was new to this command and another one started it first.
 * The session's listeners, correlation and timeout apply as in any session; its after-commit listeners run once the
 * transaction has really committed, whoever owns it.
 *
 * Retry at the HANDLER level re-runs the whole attempt from a fresh read on a new session, so the decision is always
 * made from current state. That makes 40001 at Serializable and the optimistic version conflict safe to retry, which
 * a batch replay (Marten) must refuse. Unknown outcomes (a lost commit response) and deterministic errors are never
 * re-run, and nothing is re-run under a strategy that does not own its transaction.
 *
 * Built with [builder] (Java and Kotlin alike), or the two constructors for the common cases. A singleton: one per
 * store, shared by every thread.
 */
class CommandPipeline private constructor(b: Builder) {
    /** Owned transactions on [store]'s data source, with the store's settings. */
    constructor(store: DocumentStore) : this(Builder(store))

    /** Owned transactions on [store]'s data source with [options]. */
    constructor(store: DocumentStore, options: PipelineOptions) : this(Builder(store).options(options))

    /** The store whose schema, serializer, composite cache and sessions this pipeline uses. */
    @JvmField val store: DocumentStore = b.store
    private val dataSource: DataSource = store.options.dataSource
    @JvmField val options: PipelineOptions = b.options ?: store.options.resilience.pipelineOptions()
    @JvmField val rules: WriteRetryRules = b.rules ?: store.writePolicy.rules

    /** How the session of each attempt is opened: its tenant, timeout and listeners. The isolation is [PipelineOptions.isolation]. */
    @JvmField val sessionOptions: SessionOptions = b.sessionOptions

    /** Where the transaction comes from. Mutable for tests; configure it through [Builder.transactionStrategy]. */
    @JvmField var transactions: TransactionStrategy = b.strategy
        ?: OwnedTransactions(dataSource, options.isolation,
            if (options.allowAmbientTransaction) AmbientTransactionDetector.NONE else b.ambient ?: AmbientTransactionDetector.defaultDetector())

    /** Told about every command (#10). The store's observer by default. Mutable for tests. */
    @JvmField var observer: StoreObserver = b.observer ?: store.options.observer

    /**
     * Receives the appended events INSIDE the transaction, before the append composite is executed, with the session
     * so it can queue operations for the same composite (the Modulith publication fold-in). Runs on every attempt
     * that gets that far; only the committed attempt's effects survive.
     */
    fun interface EventSink { fun publish(stream: UUID, events: List<NewEvent>, firstVersion: Long, session: DocumentSession) }
    @JvmField var eventSink: EventSink? = b.eventSink

    /** Test hook: runs after load and decide, right before the append composite is sent, with the attempt's connection. */
    fun interface AttemptHook {
        @Throws(Exception::class)
        fun run(attempt: Int, connection: Connection)
    }
    @JvmField var beforeAppend: AttemptHook? = null

    private val schema: Identifier = Identifier.of(store.options.databaseSchemaName)
    private val defaultSnapshotTable = DbObjectName(schema, DEFAULT_SNAPSHOT_TABLE)
    private val timeoutMillis: Long = (sessionOptions.timeout ?: store.options.commandTimeout).toMillis()

    /**
     * Configures a [CommandPipeline]. Every setting has a default; future settings are new members here, never new
     * constructor parameters (#10, binary compatibility).
     */
    class Builder(internal val store: DocumentStore) {
        internal var options: PipelineOptions? = null
        internal var rules: WriteRetryRules? = null
        internal var sessionOptions: SessionOptions = SessionOptions.DEFAULTS
        internal var strategy: TransactionStrategy? = null
        internal var ambient: AmbientTransactionDetector? = null
        internal var observer: StoreObserver? = null
        internal var eventSink: EventSink? = null

        /** The store's `resilience.pipelineOptions()` by default. */
        fun options(value: PipelineOptions): Builder { options = value; return this }
        /** The store's write retry rules by default. */
        fun rules(value: WriteRetryRules): Builder { rules = value; return this }
        /** How each attempt's session is opened: tenant, timeout, listeners. The defaults by default. */
        fun sessionOptions(value: SessionOptions): Builder { sessionOptions = value; return this }
        /** Where transactions come from. [OwnedTransactions] (mode A) on the store's data source by default. */
        fun transactionStrategy(value: TransactionStrategy): Builder { strategy = value; return this }
        /**
         * The default owned strategy's guard against an ambient framework transaction ([AmbientSpring] by default).
         * Ignored with an explicit [transactionStrategy], and when [PipelineOptions.allowAmbientTransaction] is on.
         */
        fun ambientTransactionDetector(value: AmbientTransactionDetector): Builder { ambient = value; return this }
        /** The store's observer by default. */
        fun observer(value: StoreObserver): Builder { observer = value; return this }
        fun eventSink(value: EventSink?): Builder { eventSink = value; return this }
        fun build(): CommandPipeline = CommandPipeline(this)
    }

    companion object {
        @JvmStatic fun builder(store: DocumentStore): Builder = Builder(store)
    }

    /** Handle one command. Thread-safe: every call has its own session, unit of work and context. */
    fun <C, S> handle(decider: Decider<C, S>, command: C): CommandResult = handle(decider, command, transactions)

    /**
     * Handle one command in [strategy]'s transaction instead of the configured one: a [CallerOwnedTransaction] on the
     * caller's own JDBC connection, say. A strategy that does not own its transaction gets exactly one attempt.
     */
    fun <C, S> handle(decider: Decider<C, S>, command: C, strategy: TransactionStrategy): CommandResult {
        val stream = decider.streamId(command)
        var built: UnitOfWork? = null // BatchReplay only: the batch built on attempt 1
        var replayed: StreamAction? = null // and its stream, whose events take their versions from each answer
        var appended = 0
        return attempts(strategy, { built?.reset() }) { ctx, attempt, conn ->
            val replay = built
            if (replay != null) {
                // Marten's model, the #5528 negative control: the batch built on attempt 1, sent again as it is
                beforeAppend?.run(attempt, conn)
                send(ctx, conn, replay)
                return@attempts CommandResult(replayed?.let(::lastVersion) ?: -1L, attempt, appended)
            }
            val session = store.openBoundSession(sessionOptions, conn, strategy, ctx, CommandKind.Command)
            val loaded = load(session, decider, stream)
            val events = decider.decide(command, loaded.state)
            appended = events.size
            if (events.isEmpty()) return@attempts CommandResult(loaded.version, attempt, 0)
            val append = queueAppend(session, decider, stream, loaded, events)
            eventSink?.publish(stream, events, loaded.version + 1, session)
            if (options.rerun == RerunMode.BatchReplay) {
                val uow = session.core.unitOfWork
                // what a save does before it sends: the stream becomes its statement, ahead of the snapshot's
                if (SessionEvents.queue(session.core, uow)) uow.sortWith(SessionEvents.EVENTS_FIRST)
                uow.build()
                built = uow
                replayed = append
                beforeAppend?.run(attempt, conn)
                send(ctx, conn, uow)
            } else {
                beforeAppend?.run(attempt, conn)
                session.saveChanges() // one composite, one round trip; resets the unit of work, and the rentals with it
            }
            CommandResult(lastVersion(append), attempt, events.size)
        }
    }

    /**
     * Run [handler] with a session, in a transaction: the handler reads and queues its work on the session, and the
     * pipeline saves it. Re-run from the start, on a new session, by the same rules as [handle]. Returns what the
     * handler returned on the attempt that committed.
     */
    fun <C, R> execute(command: C, handler: SessionHandler<C, R>): R = execute(command, handler, transactions)

    /** [execute] in [strategy]'s transaction instead of the configured one. */
    fun <C, R> execute(command: C, handler: SessionHandler<C, R>, strategy: TransactionStrategy): R =
        attempts(strategy, {}) { ctx, attempt, conn ->
            val session = store.openBoundSession(sessionOptions, conn, strategy, ctx, CommandKind.Command)
            val result = handler.handle(command, session)
            beforeAppend?.run(attempt, conn)
            session.saveChanges()
            result
        }

    private fun interface Attempt<R> { fun run(ctx: AttemptContext, attempt: Int, conn: Connection): R }

    /** The attempt loop: every attempt in a transaction of [tx], re-run by the pipeline's rules while [tx] owns it. */
    private fun <R> attempts(tx: TransactionStrategy, finished: Runnable, work: Attempt<R>): R {
        val ctx = AttemptContext()
        val obs = observer
        val owns = tx.ownsTransaction()
        ctx.reset(ownsTransaction = owns)
        ctx.observer = obs
        ctx.kind = CommandKind.Command
        val started = if (obs === StoreObserver.NONE) 0L else System.nanoTime()
        obs.commandStarted(CommandKind.Command)
        var attempt = 1
        while (true) {
            ctx.attempts = attempt
            ctx.sentWrites = false
            try {
                val current = attempt
                // Once per store, before the attempt's connection is taken: the check uses one of its own. Inside the
                // attempt, so a database that cannot be reached here is an attempt that never started, and is re-run.
                ctx.phase = Phase.Acquire
                store.storage.ensureEventStorageExists()
                val result = tx.inTransaction(ctx, attempt, ConnectionWork { conn -> work.run(ctx, current, conn) })
                finished.run()
                if (obs !== StoreObserver.NONE) {
                    // Owned: returning means committed. Otherwise the caller commits later, or rolls back.
                    if (owns) obs.committed(CommandKind.Command, current, System.nanoTime() - started)
                    else {
                        tx.afterCommit(ctx) { obs.committed(CommandKind.Command, current, System.nanoTime() - started) }
                        obs.commandHandedOver(CommandKind.Command, current, System.nanoTime() - started)
                    }
                }
                return result
            } catch (e: Throwable) {
                val o = classify(e, ctx)
                ctx.lastOutcome = o
                obs.attemptFailed(CommandKind.Command, attempt, o, e)
                // An Error is reported like any failure and never re-run, whatever caused it
                if (e !is Exception || !shouldRerun(o, e, ctx, attempt)) {
                    finished.run()
                    obs.commandFailed(CommandKind.Command, attempt, o, e)
                    throw e
                }
                pause(o, attempt)
                attempt++
            }
        }
    }

    /** Send a built unit of work on [conn], outside a session: the batch replay. */
    private fun send(ctx: AttemptContext, conn: Connection, uow: UnitOfWork) {
        val failures = uow.failures
        failures.clear()
        ctx.sentWrites = true
        for (i in 0 until uow.pageCount) {
            val page = uow.page(i)
            if (page.containsTransactionControl) ctx.sqlMayCommit = true
            store.pageExecutor.executePage(conn, page, failures, timeoutMillis, ctx.observer)
        }
        if (failures.isNotEmpty()) throw if (failures.size == 1) failures[0] else AggregateFailureException(ArrayList(failures))
        ctx.observer.flushed(CommandKind.Command, uow.pageCount, uow.operations.size)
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

    /** The decider's state out of its snapshot document, for the #5528 controls. */
    private inner class SnapshotState<C, S>(private val decider: Decider<C, S>, private val stream: UUID) : QueryHandler<S> {
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("select data::text from ").appendIdentifier(snapshotTable(decider)).append(" where id = ").appendParameter(stream)
        }

        override fun handle(rs: ResultSet, index: Int): S {
            val state = decider.initial()
            return if (rs.next()) decider.fromSnapshot(rs.getString(1)) ?: state else state
        }
    }

    private fun snapshotTable(decider: Decider<*, *>): DbObjectName {
        val table = decider.snapshotTable
        return if (table === DEFAULT_SNAPSHOT_TABLE) defaultSnapshotTable else DbObjectName(schema, table)
    }

    /**
     * Stream version [for update] and its events (or its snapshot document): ONE composite, ONE round trip, through
     * the session's batch. The two statements are the ones a fetch for writing sends (#8): the version as Marten
     * reads it, and the stream's events in Marten's order, the archived and skipped ones left out.
     */
    private fun <C, S> load(session: SessionImpl, decider: Decider<C, S>, stream: UUID): Loaded<S> {
        val storage: EventStorage = store.events
        storage.assertGuidIdentity()
        val core = session.core
        core.assertOpen()
        val version = Capture(storage.streamVersion(stream, null, session.tenantId, options.exclusive))
        val state: Capture<S> = Capture(
            if (options.stateFromSnapshot) SnapshotState(decider, stream)
            else storage.foldStream(stream, session.tenantId, decider.initial()) { state, type, json -> decider.evolve(state, type, json) },
        )
        core.batch.enlist(version)
        core.batch.enlist(state)
        core.read()
        @Suppress("UNCHECKED_CAST")
        return Loaded(version.value ?: 0L, state.value as S)
    }

    /**
     * Load a stream's version and state through [session]: the load step of [handle], for a [SessionHandler] that
     * decides for itself.
     */
    fun <C, S> load(session: DocumentSession, decider: Decider<C, S>, stream: UUID): Loaded<S> = load(
        session as? SessionImpl ?: throw IllegalArgumentException(
            "The pipeline loads through the session it handed to the handler, not through a ${session.javaClass.name}"),
        decider, stream)

    /** The version the append's answer gave its last event. */
    private fun lastVersion(append: StreamAction): Long = append.events().let { it[it.size - 1].version() }

    private fun <C, S> queueAppend(session: SessionImpl, decider: Decider<C, S>, stream: UUID, loaded: Loaded<S>, events: List<NewEvent>): StreamAction {
        val append = (session.events as SessionEvents).appendSerialized(stream, events, if (options.optimistic) loaded.version else null)
        var state = loaded.state
        for (ev in events) state = decider.evolve(state, ev.type, ev.json)
        decider.snapshot(state)?.let { session.queueOperation(UpsertDocument(snapshotTable(decider), stream, it, UUID.randomUUID())) }
        return append
    }
}
