package net.jasperfx.weasel

import net.jasperfx.weasel.connections.HikariDataSources
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.RawStatement
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource

/**
 * #10: the executors run through a [TransactionStrategy] and report to a [StoreObserver]. The three spike-2 modes are
 * covered by marten's and critterstack-spring's tests; these pin the seam itself.
 */
class TransactionStrategyTests {
    companion object {
        lateinit var ds: com.zaxxer.hikari.HikariDataSource

        @JvmStatic @BeforeAll fun start() {
            ds = Db.dataSource(maxPool = 2)
            Db.exec("create schema if not exists tx_strategy; drop table if exists tx_strategy.rows; create table tx_strategy.rows (id uuid primary key, note text)")
        }

        @JvmStatic @AfterAll fun stop() { ds.close(); Db.exec("drop schema if exists tx_strategy cascade") }
    }

    private fun rows(id: UUID) = Db.scalarLong("select count(*) from tx_strategy.rows where id = ?", id)
    private fun insert(id: UUID) = RawStatement("insert into tx_strategy.rows (id, note) values (?, 'x')", id)

    /** Records every callback as a line, in order. */
    private class Recording : StoreObserver {
        val lines = ArrayList<String>()
        override fun commandStarted(kind: CommandKind) { lines.add("started $kind") }
        override fun phaseStarted(phase: Phase, attempt: Int) { lines.add("$phase $attempt") }
        override fun flushed(kind: CommandKind, pages: Int, operations: Int) { lines.add("flushed $pages/$operations") }
        override fun attemptFailed(kind: CommandKind, attempt: Int, outcome: Outcome, failure: Throwable) { lines.add("failed $attempt $outcome") }
        override fun committed(kind: CommandKind, attempts: Int, elapsedNanos: Long) { lines.add("committed $attempts"); assertTrue(elapsedNanos > 0) }
        override fun commandFailed(kind: CommandKind, attempts: Int, outcome: Outcome, failure: Throwable) { lines.add("gave up $attempts $outcome") }
        override fun commandHandedOver(kind: CommandKind, attempts: Int, elapsedNanos: Long) { lines.add("handed over $attempts"); assertTrue(elapsedNanos > 0) }
    }

    /** Delegates to owned transactions and counts what the executors asked of it. */
    private class Counting(private val inner: TransactionStrategy) : TransactionStrategy {
        var transactions = 0; var reads = 0
        var readAutoCommit: Boolean? = null
        override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R { transactions++; return inner.inTransaction(ctx, attempt, work) }
        override fun <R> read(attempt: Int, work: ConnectionWork<R>): R { reads++; return inner.read(attempt) { c -> readAutoCommit = c.autoCommit; work.run(c) } }
        override fun afterCommit(ctx: AttemptContext, action: Runnable) = inner.afterCommit(ctx, action)
        override fun ownsTransaction() = inner.ownsTransaction()
    }

    @Test
    fun a_unit_of_work_runs_through_the_strategy_and_reports_every_step_to_the_observer() {
        val strategy = Counting(OwnedTransactions(ds))
        val observer = Recording()
        val exec = BatchExecutor(strategy).also { it.observer = observer }
        val id = UUID.randomUUID()
        exec.execute(UnitOfWork().add(insert(id)).add(insert(UUID.randomUUID())))
        assertEquals(1, strategy.transactions)
        assertEquals(1, rows(id))
        assertEquals(listOf("started UnitOfWork", "Acquire 1", "Begin 1", "Execute 1", "flushed 1/2", "Commit 1", "AfterCommit 1", "committed 1"), observer.lines)
    }

    @Test
    fun a_failed_unit_of_work_reports_the_attempt_and_the_final_failure_and_commits_nothing() {
        val observer = Recording()
        val exec = BatchExecutor(ds).also { it.observer = observer }
        val id = UUID.randomUUID()
        assertThrows(CommandException::class.java) {
            exec.execute(UnitOfWork().add(insert(id)).add(RawStatement("insert into tx_strategy.no_such_table values (1)")))
        }
        assertEquals(0, rows(id))
        assertEquals(listOf("started UnitOfWork", "Acquire 1", "Begin 1", "Execute 1", "failed 1 Deterministic", "gave up 1 Deterministic"), observer.lines)
    }

    @Test
    fun a_strategys_own_refusal_before_it_asks_for_a_connection_is_never_re_run() {
        // The ambient guard throws at Phase.Acquire with no JDBC failure behind it. It used to be classified NotStarted
        // under the default rules, and the pipeline re-ran it until its attempts ran out.
        assertEquals(Outcome.Deterministic, WriteRetryClassifier.classify(AmbientTransactionException(), Phase.Acquire, WriteRetryRules.BeyondMarten, true))
        val always = OwnedTransactions(ds, Connection.TRANSACTION_READ_COMMITTED) { true }
        val exec = BatchExecutor(always, RetryPolicy(baseDelayMs = 1))
        assertThrows(AmbientTransactionException::class.java) { exec.execute(UnitOfWork().add(insert(UUID.randomUUID()))) }
        assertEquals(1, exec.lastAttempts)
        assertEquals(Outcome.Deterministic, exec.lastOutcome)
        // NONE turns the guard off.
        val id = UUID.randomUUID()
        BatchExecutor(OwnedTransactions(ds, Connection.TRANSACTION_READ_COMMITTED, AmbientTransactionDetector.NONE)).execute(UnitOfWork().add(insert(id)))
        assertEquals(1, rows(id))
    }

    /** #35: what a test logger is built on. */
    private class Statements : StoreObserver {
        val sql = ArrayList<String>()
        override fun executing(sql: String) { this.sql.add(sql) }
    }

    @Test
    fun the_observer_is_given_each_composite_once_per_round_trip_and_never_a_bound_value() {
        val observer = Statements()
        val exec = BatchExecutor(ds).also { it.observer = observer }
        val first = UUID.randomUUID(); val second = UUID.randomUUID()
        exec.execute(UnitOfWork().add(insert(first)).add(insert(second)))

        assertEquals(1, observer.sql.size, "two operations, one composite, one call")
        val composite = observer.sql.single()
        assertEquals(2, Regex("insert into tx_strategy.rows").findAll(composite).count(), composite)
        assertTrue(composite.contains("?"), composite)
        assertTrue(!composite.contains(first.toString()) && !composite.contains(second.toString()), "the values are bound, so they are not in the text")
    }

    @Test
    fun the_observer_is_given_the_composite_again_on_every_attempt_and_for_a_failing_one() {
        val observer = Statements()
        val exec = BatchExecutor(ds).also { it.observer = observer }
        val id = UUID.randomUUID()
        exec.execute(UnitOfWork().add(insert(id)))
        assertThrows(Exception::class.java) { exec.execute(UnitOfWork().add(insert(id))) } // the same key: refused by the server
        assertEquals(2, observer.sql.size, "the refused composite was reported before it was sent")
        assertEquals(observer.sql[0], observer.sql[1])
    }

    @Test
    fun the_observer_is_given_a_batched_reads_composite() {
        val observer = Statements()
        val id = UUID.randomUUID()
        val q = BatchedQuery(OwnedTransactions(ds)).also { it.observer = observer }
        val handler = { which: UUID -> object : QueryHandler<Long> {
            override fun configureCommand(builder: CommandBuilder) { builder.append("select count(*) from tx_strategy.rows where id = ").appendParameter(which) }
            override fun handle(rs: ResultSet, index: Int): Long? { rs.next(); return rs.getLong(1) }
        } }
        q.add(handler(id)); q.add(handler(UUID.randomUUID()))
        q.execute()

        assertEquals(1, observer.sql.size, "two reads, one composite")
        assertEquals(2, Regex("select count").findAll(observer.sql.single()).count())
        assertTrue(!observer.sql.single().contains(id.toString()))
    }

    @Test
    fun a_batched_read_goes_through_the_strategys_read_path_in_autocommit() {
        val id = UUID.randomUUID()
        BatchExecutor(ds).execute(UnitOfWork().add(insert(id)))
        val strategy = Counting(OwnedTransactions(ds))
        val q = BatchedQuery(strategy)
        val count = q.add(object : QueryHandler<Long> {
            override fun configureCommand(builder: CommandBuilder) { builder.append("select count(*) from tx_strategy.rows where id = ").appendParameter(id) }
            override fun handle(rs: ResultSet, index: Int): Long? { rs.next(); return rs.getLong(1) }
        })
        q.execute()
        assertEquals(1L, count.get())
        assertEquals(1, strategy.reads); assertEquals(0, strategy.transactions)
        assertEquals(true, strategy.readAutoCommit, "an owned read starts no transaction: no BEGIN, no COMMIT")
    }

    @Test
    fun a_caller_owned_transaction_is_a_strategy_whose_after_commit_actions_wait_for_its_commit() {
        Db.connect().use { c ->
            val tx = CallerOwnedTransaction(c)
            val observer = Recording()
            var afterCommits = 0
            val participant = object : TransactionParticipant { override fun afterCommit() { afterCommits++ } }
            val exec = BatchExecutor(tx).also { it.observer = observer }
            val id = UUID.randomUUID()
            exec.execute(UnitOfWork().add(insert(id)), listOf(participant))
            assertEquals(0, rows(id), "never committed by the library")
            assertEquals(0, afterCommits)
            assertEquals(listOf("started UnitOfWork", "Execute 1", "flushed 1/1", "handed over 1"), observer.lines)
            tx.commit()
            assertEquals(1, rows(id)); assertEquals(1, afterCommits)
            assertEquals("committed 1", observer.lines.last())
            // A rollback discards them.
            val gone = UUID.randomUUID()
            exec.execute(UnitOfWork().add(insert(gone)), listOf(participant))
            tx.rollback()
            assertEquals(0, rows(gone)); assertEquals(1, afterCommits)
            assertEquals("handed over 1", observer.lines.last(), "and nothing says committed")
        }
    }

    @Test
    fun a_strategy_that_joined_a_transaction_can_tell_a_failure_after_writes_were_sent_from_one_before() {
        val sent = ArrayList<Boolean>()
        var refuse = false
        ds.connection.use { c ->
            c.autoCommit = false
            val joined = object : TransactionStrategy {
                override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R =
                    try { check(!refuse) { "refused" }; work.run(c) } catch (e: Throwable) { sent.add(ctx.sentWrites); throw e }
                override fun <R> read(attempt: Int, work: ConnectionWork<R>): R = work.run(c)
                override fun afterCommit(ctx: AttemptContext, action: Runnable) = Unit
                override fun ownsTransaction() = false
            }
            val exec = BatchExecutor(joined)
            assertThrows(CommandException::class.java) { exec.execute(UnitOfWork().add(RawStatement("insert into tx_strategy.no_such_table values (1)"))) }
            c.rollback()
            // the next unit of work starts from "nothing sent", whatever became of the last one
            refuse = true
            assertThrows(IllegalStateException::class.java) { exec.execute(UnitOfWork().add(insert(UUID.randomUUID()))) }
            c.rollback()
        }
        assertEquals(listOf(true, false), sent)
    }

    @Test
    fun hikari_is_optional_and_the_plain_java_factory_uses_it_when_present() {
        assertTrue(HikariDataSources.available) // the test fixtures bring it; weasel's consumers do not inherit it
        val pool = HikariDataSources.create(Db.url(), Db.props())
        try {
            assertEquals(Db.url(), HikariDataSources.jdbcUrlOf(pool))
            assertEquals(1L, pool.connection.use { c -> c.createStatement().use { s -> s.executeQuery("select 1").use { it.next(); it.getLong(1) } } })
            assertTrue(HikariDataSources.softEvict(pool))
            assertFalse(HikariDataSources.isClosedPool(pool))
        } finally {
            (pool as AutoCloseable).close()
        }
        assertTrue(HikariDataSources.isClosedPool(pool))
        val plain: DataSource = org.postgresql.ds.PGSimpleDataSource()
        assertFalse(HikariDataSources.softEvict(plain)); assertNull(HikariDataSources.jdbcUrlOf(plain))
    }
}
