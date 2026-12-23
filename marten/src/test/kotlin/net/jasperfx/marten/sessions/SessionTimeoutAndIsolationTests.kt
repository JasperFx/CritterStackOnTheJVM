package net.jasperfx.marten.sessions

import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.load
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.ConcurrentUpdateException
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.SqlStates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Duration

/**
 * The command timeout and the isolation levels of a session (#33): a slow statement is cancelled at the session's
 * limit, on the write path and the read path, and a repeatable-read session holds one snapshot while a read-committed
 * one holds nothing.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SessionTimeoutAndIsolationTests : StoreContext<TimeoutSessions>(TimeoutSessions::class.java) {
    // One connection: a session that keeps it between calls makes the next caller fail.
    private val single get() = fixture.single
    private val overOne get() = fixture.overOne

    private fun sqlState(failure: Throwable): String? {
        var t: Throwable? = failure
        while (t != null) {
            if (t is SQLException && t.sqlState != null) return t.sqlState
            t = t.cause
        }
        return null
    }

    private fun elapsedMillis(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000
    }

    private class Sleep(val seconds: Int) : QueryHandler<Boolean> {
        override fun configureCommand(builder: CommandBuilder) { builder.append("select pg_sleep(").appendParameter(seconds).append(")") }
        override fun handle(rs: ResultSet, index: Int): Boolean = rs.next()
    }

    @Test
    fun a_slow_statement_in_a_save_is_cancelled_at_the_stores_command_timeout() {
        store.lightweightSession().use { session ->
            session.storeDocument(Target(name = "rolled-back-with-the-rest"))
            session.queueSqlCommand("select pg_sleep(?)", 5)
            var failure: Throwable? = null
            val ms = elapsedMillis { failure = assertThrows(Exception::class.java) { session.saveChanges() } }
            assertEquals(SqlStates.QUERY_CANCELED, sqlState(failure!!), failure.toString())
            assertTrue(ms < 3_000, "cancelled after $ms ms, long before the statement's 5 s; and attempted once, never re-run")
            assertTrue(session.pendingChanges.hasOutstandingWork())
            // the session is still usable: the cancelled attempt's connection went back, rolled back
            session.ejectAllPendingChanges()
            session.queueSqlCommand("select pg_sleep(?)", 0)
            session.saveChanges()
        }
    }

    @Test
    fun a_sessions_own_timeout_replaces_the_stores() {
        // longer than the store's 400 ms: the statement finishes
        store.lightweightSession(SessionOptions.builder().timeout(Duration.ofSeconds(10)).build()).use { session ->
            session.queueSqlCommand("select pg_sleep(?)", 1)
            session.saveChanges()
        }
        // zero is no limit at all
        store.lightweightSession(SessionOptions.builder().timeout(Duration.ZERO).build()).use { session ->
            session.queueSqlCommand("select pg_sleep(?)", 1)
            session.saveChanges()
        }
        // shorter than a second, which JDBC's own whole-second timeout could not express
        store.lightweightSession(SessionOptions.builder().timeout(Duration.ofMillis(150)).build()).use { session ->
            session.queueSqlCommand("select pg_sleep(?)", 5)
            var failure: Throwable? = null
            val ms = elapsedMillis { failure = assertThrows(Exception::class.java) { session.saveChanges() } }
            assertEquals(SqlStates.QUERY_CANCELED, sqlState(failure!!))
            assertTrue(ms < 3_000, "cancelled after $ms ms")
        }
    }

    @Test
    fun a_slow_read_is_cancelled_too_and_is_not_retried() {
        store.querySession(SessionOptions.builder().timeout(Duration.ofMillis(300)).build()).use { session ->
            val batch = session.createBatchQuery() as QueryBatchImpl
            val slept = batch.query(Sleep(5))
            var failure: Throwable? = null
            val ms = elapsedMillis { failure = assertThrows(Exception::class.java) { batch.execute() } }
            assertEquals(SqlStates.QUERY_CANCELED, sqlState(failure!!), failure.toString())
            assertTrue(ms < 3_000, "cancelled after $ms ms: one attempt, not the read policy's four")
            assertFalse(slept.isReady)
        }
    }

    @Test
    fun a_held_transaction_is_cancelled_at_the_timeout_as_well() {
        val options = SessionOptions.builder().isolationLevel(IsolationLevel.REPEATABLE_READ).timeout(Duration.ofMillis(300)).build()
        store.lightweightSession(options).use { session ->
            session.queueSqlCommand("select pg_sleep(?)", 5)
            var failure: Throwable? = null
            val ms = elapsedMillis { failure = assertThrows(Exception::class.java) { session.saveChanges() } }
            assertEquals(SqlStates.QUERY_CANCELED, sqlState(failure!!))
            assertTrue(ms < 3_000, "cancelled after $ms ms")
        }
    }

    @Test
    fun a_read_committed_session_holds_no_connection_between_calls() {
        val target = Target(name = "shared"); fixture.seed(target)
        overOne.lightweightSession().use { first ->
            assertEquals("shared", first.load<Target>(target.id)!!.name)
            assertFalse(single.isCheckedOut)
            // a second session works while the first is open: nothing is held
            overOne.lightweightSession().use { second ->
                second.storeDocument(target.copy(name = "changed"))
                second.saveChanges()
            }
            assertEquals("changed", first.load<Target>(target.id)!!.name, "and the first sees what was committed since")
        }
    }

    @Test
    fun a_repeatable_read_session_keeps_one_snapshot_until_it_saves_or_closes() {
        val target = Target(name = "v1"); fixture.seed(target)
        val options = SessionOptions.builder().isolationLevel(IsolationLevel.REPEATABLE_READ).build()
        store.lightweightSession(options).use { session ->
            assertEquals("v1", session.load<Target>(target.id)!!.name) // the snapshot starts here
            fixture.seed(target.copy(name = "v2"))
            assertEquals("v1", session.load<Target>(target.id)!!.name, "the same snapshot, whatever committed since")

            // saving ends the transaction; the next read starts a new one
            session.queueSqlCommand("select 1")
            session.saveChanges()
            assertEquals("v2", session.load<Target>(target.id)!!.name)
        }
    }

    @Test
    fun a_held_session_takes_its_connection_at_the_first_read_and_returns_it_at_close() {
        val target = Target(name = "held"); fixture.seed(target)
        val options = SessionOptions.builder().isolationLevel(IsolationLevel.SERIALIZABLE).build()
        val session = overOne.querySession(options)
        assertFalse(single.isCheckedOut, "opening takes nothing")
        assertEquals("held", session.load<Target>(target.id)!!.name)
        assertTrue(single.isCheckedOut, "the transaction is held from the first read")
        assertEquals("held", session.load<Target>(target.id)!!.name)
        session.close()
        assertFalse(single.isCheckedOut, "close rolls back and gives it back")

        // and a save gives it back as well
        overOne.lightweightSession(options).use { writer ->
            writer.storeDocument(target.copy(name = "written-at-serializable"))
            writer.saveChanges()
            assertFalse(single.isCheckedOut)
        }
        assertTrue(fixture.json(fixture.targetsTable, target.id)!!.contains("written-at-serializable"))
    }

    @Test
    fun a_save_on_a_stale_snapshot_fails_once_and_is_not_replayed() {
        val target = Target(name = "base"); fixture.seed(target)
        val options = SessionOptions.builder().isolationLevel(IsolationLevel.REPEATABLE_READ).build()
        store.lightweightSession(options).use { session ->
            val mine = session.load<Target>(target.id)!!
            fixture.seed(target.copy(name = "someone else's")) // commits after this session's snapshot
            mine.name = "decided on a stale read"
            session.storeDocument(mine)
            val written = fixture.targets.upsertsWritten.get()
            // marten#5528: 40001 is never replayed, because the decision was made on a snapshot that is gone
            assertThrows(ConcurrentUpdateException::class.java) { session.saveChanges() }
            assertEquals(written + 1, fixture.targets.upsertsWritten.get(), "one attempt")
            assertTrue(session.pendingChanges.hasOutstandingWork())
        }
        assertTrue(fixture.json(fixture.targetsTable, target.id)!!.contains("someone else's"))
    }
}

/**
 * The shared store of [SessionTimeoutAndIsolationTests]. Its own limit is short, so the default is what cancels in
 * the first test; [overOne] is a second store in the same schema over one connection.
 */
class TimeoutSessions : SessionsFixture("sessions_timeout") {
    internal val single = SingleConnectionDataSource()
    internal val overOne: net.jasperfx.marten.DocumentStore by lazy { sessionStore(schemaName, single) }

    override fun configure(options: net.jasperfx.marten.StoreOptions.Builder) {
        super.configure(options)
        options.commandTimeout(Duration.ofMillis(400))
    }

    override fun close() {
        super.close()
        single.close()
    }
}
