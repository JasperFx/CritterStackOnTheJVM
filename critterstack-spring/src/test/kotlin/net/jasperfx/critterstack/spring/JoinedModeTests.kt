package net.jasperfx.critterstack.spring

import net.jasperfx.weasel.*

import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.postgresql.PGConnection
import org.postgresql.util.PSQLException
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.UnexpectedRollbackException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** Spike 2 Q3: mode C, one test per rule. */
class JoinedModeTests {
    companion object {
        lateinit var ctx: ConfigurableApplicationContext
        lateinit var svc: JoinedService
        lateinit var ds: DataSource
        lateinit var direct: DataSource

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); Toxi.clear()
            Db.exec("drop table if exists app_rows; create table app_rows (id uuid primary key, note text)")
            ctx = SpringCtx.start(proxied = false)
            svc = ctx.getBean(JoinedService::class.java)
            ds = ctx.getBean(DataSource::class.java)
            direct = Db.dataSource(maxPool = 2)
        }

        @JvmStatic @AfterAll fun stop() { ctx.close(); (direct as AutoCloseable).close() }
    }

    private fun joinedPipeline(): CommandPipeline = PipelineStore.pipeline(ds).also { it.transactions = JoinedTransactions(ds); svc.pipeline = it }
    private fun newStream(): UUID = UUID.randomUUID().also { PipelineStore.pipeline(direct).handle(Accounts, Accounts.Open(it)) }
    private fun deposits(stream: UUID) = Db.scalarLong("select count(*) from command_pipeline.mt_events where stream_id = ? and type = 'deposited'", stream)
    private fun appRow(id: UUID) = Db.scalarLong("select count(*) from app_rows where id = ?", id)
    private fun pid(c: java.sql.Connection) = c.unwrap(PGConnection::class.java).backendPID
    private fun rule(text: String) = Results.line("s2-q3", "- $text")

    @Test
    fun same_physical_connection_as_jdbc_template() {
        val p = joinedPipeline()
        val stream = newStream()
        var storePid = -1
        p.beforeAppend = CommandPipeline.AttemptHook { _, c -> storePid = pid(c) }
        val templatePid = svc.inTransaction {
            val t = svc.jdbc.queryForObject("select pg_backend_pid()", Int::class.java)!!
            p.handle(Accounts, Accounts.Deposit(stream, 1))
            t
        }
        assertEquals(templatePid, storePid)
        rule("Same physical connection as `JdbcTemplate` in the same transaction: backend pid $storePid for both. ✓")
    }

    @Test
    fun never_commits_and_the_callers_rollback_undoes_the_store() {
        val p = joinedPipeline()
        val stream = newStream()
        var visibleOutside = -1L
        val e = assertThrows(IllegalStateException::class.java) {
            svc.inTransaction {
                p.handle(Accounts, Accounts.Deposit(stream, 1))
                visibleOutside = deposits(stream) // another connection, before the caller commits
                throw IllegalStateException("caller fails after the store succeeded")
            }
        }
        assertTrue(e != null)
        assertEquals(0, visibleOutside); assertEquals(0, deposits(stream))
        rule("The store never commits: its events are invisible to another connection before the caller commits (0), and the caller's rollback removes them (0). ✓")
    }

    @Test
    fun a_failed_flush_marks_rollback_only_and_surfaces_the_unwrapped_cause() {
        val p = joinedPipeline()
        val stream = newStream()
        val appId = UUID.randomUUID()
        p.beforeAppend = CommandPipeline.AttemptHook { attempt, _ -> if (attempt == 1) PipelineStore.pipeline(direct).handle(Accounts, Accounts.Deposit(stream, 1000)) }
        var surfaced: Throwable? = null
        val e = assertThrows(UnexpectedRollbackException::class.java) {
            svc.inTransaction {
                svc.jdbc.update("insert into app_rows values (?, 'caller work')", appId)
                try { p.handle(Accounts, Accounts.Deposit(stream, 1)) } catch (t: Throwable) { surfaced = t } // the caller swallows it
            }
        }
        assertTrue(e != null)
        assertTrue(surfaced is EventStreamUnexpectedMaxEventIdException, "got $surfaced")
        assertEquals(0, appRow(appId)); assertEquals(1, deposits(stream)) // only the interfering deposit
        rule("A failed flush marks the transaction rollback-only: the caller swallowed `${surfaced!!.javaClass.simpleName}` (our exception, not a Spring `DataAccessException`) and its commit became `UnexpectedRollbackException`; the caller's own row was rolled back. ✓")
    }

    @Test
    fun a_refused_command_does_not_mark_rollback_only() {
        val p = joinedPipeline()
        val stream = newStream()
        val appId = UUID.randomUUID()
        svc.inTransaction {
            svc.jdbc.update("insert into app_rows values (?, 'caller work')", appId)
            assertThrows(Accounts.InsufficientFunds::class.java) { p.handle(Accounts, Accounts.Withdraw(stream, 5)) }
        }
        assertEquals(1, appRow(appId))
        rule("A refused command (decide throws before any write) does NOT mark rollback-only: the caller caught it and committed its own row. ✓")
    }

    @Test
    fun after_commit_hooks_run_once_and_only_after_a_real_commit() {
        val p = joinedPipeline()
        val stream = newStream()
        val calls = AtomicInteger()
        var visibleWhenHookRan = -1L
        // The StoreObserver's committed callback (#10, was afterCommitHook): under a joined strategy it runs through
        // TransactionSynchronization.afterCommit, after the caller's real commit.
        p.observer = object : StoreObserver {
            override fun committed(kind: CommandKind, attempts: Int, elapsedNanos: Long) { calls.incrementAndGet(); visibleWhenHookRan = deposits(stream) }
        }
        svc.inTransaction { p.handle(Accounts, Accounts.Deposit(stream, 1)) }
        assertEquals(1, calls.get()); assertEquals(1, visibleWhenHookRan)
        runCatching { svc.inTransaction { p.handle(Accounts, Accounts.Deposit(stream, 2)); throw IllegalStateException("roll back") } }
        assertEquals(1, calls.get())
        rule("After-commit hooks run through `TransactionSynchronization.afterCommit`: once after the caller's commit (the events were already visible to another connection), never after its rollback. ✓")
    }

    @Test
    fun springs_isolation_and_read_only_reach_the_connection() {
        val p = joinedPipeline()
        val stream = newStream()
        var iso = ""
        p.beforeAppend = CommandPipeline.AttemptHook { _, c -> iso = c.createStatement().use { s -> s.executeQuery("show transaction_isolation").use { it.next(); it.getString(1) } } }
        svc.depositSerializable(stream, 1)
        assertEquals("serializable", iso)
        p.beforeAppend = null
        val e = assertThrows(Exception::class.java) { svc.depositReadOnly(stream, 1) }
        var t: Throwable? = e; var state: String? = null
        while (t != null) { if (t is PSQLException) state = t.sqlState; t = t.cause }
        assertEquals("25006", state)
        rule("Spring's isolation reaches the connection (`@Transactional(isolation = SERIALIZABLE)` → `$iso`), and read-only does too: the append fails with 25006. ✓")
    }

    @Test
    fun requires_new_gets_its_own_connection_and_transaction() {
        val p = joinedPipeline()
        val stream = newStream()
        val appId = UUID.randomUUID()
        var outerPid = -1; var innerPid = -1
        p.beforeAppend = CommandPipeline.AttemptHook { _, c -> innerPid = pid(c) }
        runCatching {
            svc.inTransaction {
                outerPid = svc.jdbc.queryForObject("select pg_backend_pid()", Int::class.java)!!
                svc.jdbc.update("insert into app_rows values (?, 'outer')", appId)
                svc.requiresNew { p.handle(Accounts, Accounts.Deposit(stream, 1)) }
                throw IllegalStateException("outer fails")
            }
        }
        assertNotEquals(outerPid, innerPid)
        assertEquals(1, deposits(stream)); assertEquals(0, appRow(appId))
        rule("`REQUIRES_NEW`: the store joins the NEW transaction (backend $innerPid vs the outer $outerPid); its events commit although the outer transaction rolls back. ✓")
    }

    @Test
    fun nested_rolls_back_only_the_stores_work_inside_the_savepoint() {
        val p = joinedPipeline()
        val stream = newStream()
        val appId = UUID.randomUUID()
        p.beforeAppend = CommandPipeline.AttemptHook { attempt, _ -> if (attempt == 1) PipelineStore.pipeline(direct).handle(Accounts, Accounts.Deposit(stream, 1000)) }
        svc.inTransaction {
            svc.jdbc.update("insert into app_rows values (?, 'outer')", appId)
            // The store fails with a SQL error (MT003) inside a NESTED scope: rollback to the savepoint, outer goes on.
            runCatching { svc.nested { p.handle(Accounts, Accounts.Deposit(stream, 1)) } }
            svc.jdbc.update("update app_rows set note = 'after nested' where id = ?", appId)
        }
        assertEquals(1, appRow(appId)); assertEquals(1, deposits(stream)) // the interfering deposit only
        rule("`NESTED`: a store failure (a SQL error, MT003) inside the savepoint scope rolls back only that scope; the outer transaction continues and commits its own row (no 25P02). ✓")
    }

    @Test
    fun no_retry_inside_a_joined_transaction_even_for_a_retryable_error() {
        val p = joinedPipeline()
        val stream = newStream()
        val attempts = AtomicInteger()
        val counting = PhaseHooks.attemptsFailed { _, _, o -> attempts.incrementAndGet(); assertEquals(Outcome.RolledBack, o) }
        Db.connect().use { lock ->
            lock.autoCommit = false
            Db.execOn(lock, "select * from command_pipeline.mt_doc_target where id = ? for update", stream)
            val ctx2 = SpringCtx.start(proxied = false, pgOptions = "-c lock_timeout=200")
            ctx2.use {
                val svc2 = it.getBean(JoinedService::class.java)
                val ds2 = it.getBean(DataSource::class.java)
                svc2.pipeline = PipelineStore.pipeline(ds2).also { pp -> pp.transactions = JoinedTransactions(ds2); pp.observer = counting }
                val e = assertThrows(CommandException::class.java) { svc2.deposit(stream, 1) }
                assertEquals("55P03", (e.cause as PSQLException).sqlState)
            }
            lock.rollback()
        }
        assertEquals(1, attempts.get())
        rule("No retry inside a joined transaction: a 55P03 that mode A would re-run (RolledBack) is attempted once and surfaced to the caller, who owns any retry, outside its transaction (cf. Marten #6360). ✓")
    }
}
