package net.jasperfx.marten

import net.jasperfx.ConcurrencyException
import net.jasperfx.marten.events.AEvent
import net.jasperfx.marten.events.SimpleAggregate
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.weasel.CallerOwnedTransaction
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.Phase
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The order of `StoreObserver`'s callbacks on a store (#15): each command and each save ends in exactly one of
 * `committed`, `commandHandedOver` or `commandFailed`, and a fetch for writing says how many events it replayed.
 */
class StoreObserverOrderTests : OneOffConfigurationsContext("store_observer") {
    /** What the test's own thread was told, in [lines], and what the store's background work was told, in [background]. */
    private class Recording : StoreObserver {
        private val test = Thread.currentThread()
        val lines = ArrayList<String>()
        val failures = ArrayList<Throwable>()
        val background = CopyOnWriteArrayList<String>()
        private fun told(line: String, failure: Throwable? = null) {
            if (Thread.currentThread() !== test) { background.add(line); return }
            lines.add(line)
            if (failure != null) failures.add(failure)
        }
        override fun commandStarted(kind: CommandKind) = told("started $kind")
        override fun phaseStarted(phase: Phase, attempt: Int) = told("$phase")
        override fun flushed(kind: CommandKind, pages: Int, operations: Int) = told("flushed")
        override fun attemptFailed(kind: CommandKind, attempt: Int, outcome: Outcome, failure: Throwable) = told("attempt $attempt $outcome", failure)
        override fun committed(kind: CommandKind, attempts: Int, elapsedNanos: Long) = told("committed $kind")
        override fun commandFailed(kind: CommandKind, attempts: Int, outcome: Outcome, failure: Throwable) = told("failed $kind $outcome", failure)
        override fun commandHandedOver(kind: CommandKind, attempts: Int, elapsedNanos: Long) = told("handed over $kind $attempts ${elapsedNanos > 0}")
        override fun fetchedForWriting(aggregateType: Class<*>, plan: String, eventsReplayed: Int) = told("fetched ${aggregateType.simpleName} $plan $eventsReplayed")
    }

    private val observer = Recording()

    /** The store, its schema and a table whose unique key is checked at COMMIT and not at the statement. */
    private fun ready(more: (StoreOptions.Builder) -> Unit = {}) {
        storeOptions { it.observer(observer); more(it) }
        store.storage.applyAllConfiguredChangesToDatabase()
        Db.exec("create table store_observer.at_commit (id int unique deferrable initially deferred); insert into store_observer.at_commit values (1)")
        observer.lines.clear()
    }

    private fun DocumentSession.refusedAtCommit() = queueSqlCommand("insert into store_observer.at_commit values (?)", 1)

    private fun sqlState(failure: Throwable) = generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().first().sqlState

    // ---- a handler that throws an Error ----

    @Test
    fun a_handlers_error_ends_the_command_and_reaches_the_caller_as_it_was_thrown() {
        ready()
        val thrown = AssertionError("not an Exception")
        var runs = 0
        val caught = assertThrows(AssertionError::class.java) {
            CommandPipeline(store).execute(1, SessionHandler<Int, Unit> { _, _ -> runs++; throw thrown })
        }
        assertSame(thrown, caught)
        assertEquals(0, caught.suppressed.size)
        assertEquals(1, runs, "never re-run")
        assertEquals(listOf("started Command", "Acquire", "Begin", "Execute", "attempt 1 Deterministic", "failed Command Deterministic"), observer.lines)
        observer.failures.forEach { assertSame(thrown, it) }
    }

    /** What it was caused by would be re-run on its own: an error never was, and is not now. */
    @Test
    fun an_error_caused_by_a_retryable_failure_is_not_re_run() {
        ready()
        var runs = 0
        assertThrows(ExceptionInInitializerError::class.java) {
            CommandPipeline(store).execute(1, SessionHandler<Int, Unit> { _, _ -> runs++; throw ExceptionInInitializerError(ConcurrencyException("moved", Any::class.java, 1)) })
        }
        assertEquals(1, runs)
        assertEquals(1, observer.lines.count { it.startsWith("failed Command") })
    }

    // ---- a session that holds its transaction ----

    private fun held(level: IsolationLevel) = store.lightweightSession(SessionOptions.builder().isolationLevel(level).build())

    @ParameterizedTest
    @EnumSource(IsolationLevel::class)
    fun a_save_refused_at_commit_is_a_failed_save_at_every_level(level: IsolationLevel) {
        ready()
        held(level).use { session ->
            session.refusedAtCommit()
            val failure = assertThrows(Exception::class.java) { session.saveChanges() }
            assertEquals("23505", sqlState(failure))
            assertEquals(listOf("flushed", "Commit", "attempt 1 Deterministic", "failed UnitOfWork Deterministic"), observer.lines.takeLast(4))
            assertSame(failure, observer.failures.last())
        }
        assertEquals(1L, Db.scalarLong("select count(*) from store_observer.at_commit"))
    }

    @ParameterizedTest
    @EnumSource(IsolationLevel::class)
    fun a_save_that_commits_is_committed_at_every_level(level: IsolationLevel) {
        ready()
        held(level).use { session ->
            session.queueSqlCommand("insert into store_observer.at_commit values (?)", 2)
            session.saveChanges()
        }
        val expected = listOf("started UnitOfWork", "Acquire", "Begin", "Execute", "flushed", "Commit", "AfterCommit", "committed UnitOfWork")
        // a session that holds its transaction began it before this save, or as it took the connection
        assertEquals(if (level == IsolationLevel.READ_COMMITTED) expected else expected - "Begin", observer.lines)
        assertEquals(2L, Db.scalarLong("select count(*) from store_observer.at_commit"))
    }

    @Test
    fun a_save_behind_an_exclusive_append_is_reported_the_same_way() {
        ready()
        val stream = UUID.randomUUID()
        session.events.startStream(stream, AEvent())
        session.saveChanges()
        observer.lines.clear()
        session.events.appendExclusive(stream, AEvent())
        session.refusedAtCommit()
        assertEquals("23505", sqlState(assertThrows(Exception::class.java) { session.saveChanges() }))
        assertEquals(listOf("started UnitOfWork", "Acquire", "Execute", "flushed", "Commit", "attempt 1 Deterministic", "failed UnitOfWork Deterministic"), observer.lines)
        // the tombstone of the event it appended is a save of the store's own, on a thread of its own
        store.close()
        assertEquals(listOf("started UnitOfWork", "Acquire", "Begin", "Execute", "flushed", "Commit", "AfterCommit", "committed UnitOfWork"), observer.background)
    }

    // ---- somebody else's transaction ----

    @Test
    fun a_command_in_the_callers_transaction_is_handed_over_and_committed_by_its_owner() {
        ready()
        val pipeline = CommandPipeline(store)
        dataSource().connection.use { connection ->
            val transaction = CallerOwnedTransaction(connection)
            pipeline.execute(1, SessionHandler<Int, Unit> { _, inner -> inner.queueSqlCommand("insert into store_observer.at_commit values (?)", 2) }, transaction)
            assertEquals(listOf("started Command", "Execute", "flushed", "handed over Command 1 true"), observer.lines)
            observer.lines.clear()
            pipeline.execute(1, SessionHandler<Int, Unit> { _, _ -> }, transaction)
            assertEquals(listOf("started Command", "Execute", "handed over Command 1 true"), observer.lines, "it wrote nothing")
            observer.lines.clear()
            transaction.commit()
            assertEquals(listOf("committed Command", "committed Command"), observer.lines)

            observer.lines.clear()
            assertThrows(CommandException::class.java) {
                pipeline.execute(1, SessionHandler<Int, Unit> { _, inner -> inner.queueSqlCommand("select 1 / ?", 0) }, transaction)
            }
            assertEquals(listOf("started Command", "Execute", "attempt 1 Deterministic", "failed Command Deterministic"), observer.lines)
            transaction.rollback()
            assertEquals(4, observer.lines.size)
        }
    }

    // ---- fetching for writing: Marten's fetch_for_writing_metrics ----

    private fun streamOf(events: Int): UUID {
        val stream = UUID.randomUUID()
        session.events.startStream(stream, List(events) { AEvent() })
        session.saveChanges()
        observer.lines.clear()
        return stream
    }

    private fun fetches() = observer.lines.filter { it.startsWith("fetched") }

    /** Marten's `a_live_aggregate_replays_its_whole_stream_on_every_fetch`. */
    @Test
    fun a_live_aggregate_replays_its_whole_stream_on_every_fetch() {
        ready()
        val stream = streamOf(3)
        store.lightweightSession().use { it.events.fetchForWriting(SimpleAggregate::class.java, stream) }
        store.lightweightSession().use { it.events.fetchForWriting(SimpleAggregate::class.java, stream, 3) }
        store.lightweightSession().use { it.events.fetchForExclusiveWriting(SimpleAggregate::class.java, stream) }
        assertEquals(List(3) { "fetched SimpleAggregate Live 3" }, fetches())
    }

    /** Marten's `an_inline_aggregate_replays_nothing`. */
    @Test
    fun an_inline_aggregate_replays_nothing() {
        ready { it.projections { p -> p.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) } }
        val stream = streamOf(3)
        store.lightweightSession().use { assertEquals(3, it.events.fetchForWriting(SimpleAggregate::class.java, stream).aggregate()!!.aCount) }
        assertEquals(listOf("fetched SimpleAggregate Inline 0"), fetches())
    }

    /** #48's other ways to fetch: each stream says its own count, and reading the latest is no fetch for writing. */
    @Test
    fun every_stream_of_a_many_fetch_and_every_fetch_in_a_batch_is_told_once() {
        ready()
        val (two, three) = streamOf(2) to streamOf(3)
        store.lightweightSession().use { it.events.fetchManyForWriting(SimpleAggregate::class.java, listOf(three, two)) }
        assertEquals(listOf("fetched SimpleAggregate Live 3", "fetched SimpleAggregate Live 2"), fetches())
        observer.lines.clear()
        store.lightweightSession().use {
            val batch = it.createBatchQuery()
            val fetched = batch.events.fetchForWriting(SimpleAggregate::class.java, two)
            batch.events.fetchLatest(SimpleAggregate::class.java, three)
            batch.execute()
            assertEquals(2, fetched.get().aggregate()!!.aCount)
            assertEquals(2, fetched.get().aggregate()!!.aCount)
        }
        store.lightweightSession().use { it.events.fetchLatest(SimpleAggregate::class.java, three) }
        assertEquals(listOf("fetched SimpleAggregate Live 2"), fetches())
    }

    /** Marten's `a_cache_hit_folds_only_the_events_after_the_cached_version`, as its histogram has it. */
    @Test
    fun a_fetch_the_write_cache_serves_replays_the_events_after_the_cached_version() {
        ready { it.events { e -> e.cacheAggregatesForWriting(SimpleAggregate::class.java) } }
        val stream = streamOf(3)
        for (appended in listOf(2, 0, 0)) store.lightweightSession().use {
            val handle = it.events.fetchForWriting(SimpleAggregate::class.java, stream)
            repeat(appended) { handle.appendOne(AEvent()) }
            it.saveChanges()
        }
        assertEquals(listOf("fetched SimpleAggregate Live 3", "fetched SimpleAggregate Live 2", "fetched SimpleAggregate Live 0"), fetches())
    }

    @Test
    fun a_fetch_of_a_stream_that_is_not_stored_replays_nothing_and_one_that_is_refused_says_nothing() {
        ready()
        val stream = streamOf(2)
        store.lightweightSession().use { it.events.fetchForWriting(SimpleAggregate::class.java, UUID.randomUUID()) }
        assertThrows(ConcurrencyException::class.java) {
            store.lightweightSession().use { it.events.fetchForWriting(SimpleAggregate::class.java, stream, 5) }
        }
        assertEquals(listOf("fetched SimpleAggregate Live 0"), fetches())
    }
}
