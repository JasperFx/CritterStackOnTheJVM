package net.jasperfx.spikes

import net.jasperfx.weasel.*

import net.jasperfx.marten.*

import eu.rekawek.toxiproxy.model.ToxicDirection
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Step 3 (Q3): what every failure looks like on pgJDBC 42.7.15 + HikariCP 7.1.0, and what state the connection is
 * left in. Each test records a row in build/spike-results/q3.md and asserts the shape the classifier relies on.
 */
@Tag("disruptive") // restarts containers and cuts Toxiproxy
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ErrorMatrixTests {
    companion object {
        @JvmStatic @BeforeAll fun schema() { PipelineStore.reset(); Toxi.clear() }
        @JvmStatic @AfterAll fun cleanup() { Toxi.clear() }
    }

    @AfterEach fun clear() = Toxi.clear()

    private fun failing(block: () -> Unit): Throwable = runCatching(block).exceptionOrNull() ?: fail("expected a failure")

    private fun row(conn: Connection, sql: String, vararg parameters: Any?) = Db.execOn(conn, sql, *parameters)

    @Test @Order(1)
    fun socket_timeout_server_responsive() {
        Db.connect(extra = mapOf("socketTimeout" to "1")).use { c ->
            c.autoCommit = false
            val pid = c.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }
            val t0 = System.nanoTime()
            val e = failing { row(c, "select pg_sleep(3)") }
            val ms = (System.nanoTime() - t0) / 1_000_000
            val stillRunning = Db.scalarLong("select count(*) from pg_stat_activity where pid = ? and state = 'active'", pid)
            Matrix.row("socket timeout, server responsive (`pg_sleep` > socketTimeout=1s)", e, Phase.Execute, c,
                "thrown after $ms ms; backend still running the statement afterwards: ${stillRunning == 1L}")
            assertEquals("08006", (e as SQLException).sqlState)
            assertTrue(e.cause is java.net.SocketTimeoutException)
            assertTrue(c.isClosed) // pgJDBC aborts the connection: it is KNOWN broken, never silently reused
        }
    }

    @Test @Order(2)
    fun socket_timeout_server_frozen() {
        Db.connect(proxied = true, extra = mapOf("socketTimeout" to "1")).use { c ->
            c.autoCommit = false
            row(c, "select 1")
            Toxi.timeout(ToxicDirection.DOWNSTREAM) // Toxiproxy `timeout` toxic, 0 = hold forever: nothing comes back
            val e = failing { row(c, "select 1") }
            Toxi.clear()
            Matrix.row("socket timeout, server frozen (Toxiproxy `timeout` toxic)", e, Phase.Execute, c)
            assertEquals("08006", (e as SQLException).sqlState)
            assertTrue(e.cause is java.net.SocketTimeoutException)
        }
    }

    @Test @Order(3)
    fun pool_exhaustion() {
        Db.dataSource(maxPool = 1, connectionTimeoutMs = 500).use { ds ->
            ds.connection.use { held ->
                val t0 = System.nanoTime()
                val e = failing { ds.connection.close() }
                val ms = (System.nanoTime() - t0) / 1_000_000
                Matrix.row("pool exhaustion (Hikari max=1, connectionTimeout=500ms)", e, Phase.Acquire, held,
                    "thrown by getConnection() after $ms ms, before anything is sent; classified at Phase.Acquire")
                assertTrue(e is SQLTransientConnectionException && e !is PSQLException)
                assertTrue((e as SQLException).sqlState == null, "no SQLSTATE while the DB is healthy")
            }
        }
    }

    @Test @Order(4)
    fun pool_cannot_connect_carries_the_last_connect_failure_sqlstate() {
        // The jvm_options §3 trap: with the DB unreachable Hikari's timeout carries 08001 from the last connect
        // attempt. A classifier keyed on 08* would call this a wire failure (or worse, the reverse).
        Toxi.proxy.disable()
        try {
            Db.dataSource(proxied = true, maxPool = 1, connectionTimeoutMs = 800).use { ds ->
                val e = failing { ds.connection.close() }
                Toxi.proxy.enable()
                Matrix.row("pool cannot connect (proxy disabled)", e, Phase.Acquire, null,
                    "Hikari copies the last connect failure's SQLSTATE onto its own timeout")
                assertTrue(e is SQLTransientConnectionException)
                assertEquals("08001", (e as SQLException).sqlState)
            }
        } finally { Toxi.proxy.enable() }
    }

    @Test @Order(5)
    fun backend_killed_while_idle_in_transaction() {
        Db.connect().use { c ->
            c.autoCommit = false
            val pid = c.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }
            Db.exec("select pg_terminate_backend(?)", pid)
            Thread.sleep(200)
            val e = failing { row(c, "select 1") }
            Matrix.row("backend killed (`pg_terminate_backend`) while idle in transaction, then execute", e, Phase.Execute, c)
            assertTrue(c.isClosed)
        }
    }

    @Test @Order(6)
    fun backend_killed_mid_statement() {
        Db.connect().use { c ->
            c.autoCommit = false
            val pid = c.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }
            val killer = Executors.newSingleThreadScheduledExecutor()
            killer.schedule({ Db.exec("select pg_terminate_backend(?)", pid) }, 300, TimeUnit.MILLISECONDS)
            val e = failing { row(c, "select pg_sleep(3)") }
            killer.shutdown()
            Matrix.row("backend killed mid-statement", e, Phase.Execute, c)
            assertEquals("57P01", (e as SQLException).sqlState)
        }
    }

    @Test @Order(7)
    fun server_statement_timeout() {
        Db.connect(extra = mapOf("options" to "-c statement_timeout=300")).use { c ->
            c.autoCommit = false
            val e = failing { row(c, "select pg_sleep(2)") }
            Matrix.row("server `statement_timeout` (300 ms)", e, Phase.Execute, c, "connection survives; transaction is FAILED until rollback")
            assertEquals("57014", (e as SQLException).sqlState)
            assertFalse(c.isClosed)
            c.rollback()
        }
    }

    @Test @Order(8)
    fun client_query_timeout_cancel() {
        Db.connect().use { c ->
            c.autoCommit = false
            val e = failing { c.createStatement().use { s -> s.queryTimeout = 1; s.execute("select pg_sleep(3)") } }
            Matrix.row("client `setQueryTimeout(1)` (cancel request)", e, Phase.Execute, c, "same SQLSTATE as statement_timeout; only the message differs")
            assertEquals("57014", (e as SQLException).sqlState)
            c.rollback()
        }
    }

    private fun prepareRows(table: String, vararg ids: UUID) {
        val sql = SqlText().append("insert into ").appendIdentifier(PipelineStore.table(table)).append(" (id, data, mt_version) values (?, '{}', gen_random_uuid())").toString()
        Db.connect().use { c -> ids.forEach { id -> Db.execOn(c, sql, id) } }
    }

    @Test @Order(9)
    fun deadlock() {
        val a = UUID.randomUUID(); val b = UUID.randomUUID()
        prepareRows("mt_doc_target", a, b)
        val c1 = Db.connect(); val c2 = Db.connect()
        c1.autoCommit = false; c2.autoCommit = false
        row(c1, "update command_pipeline.mt_doc_target set data = '{}' where id = ?", a)
        row(c2, "update command_pipeline.mt_doc_target set data = '{}' where id = ?", b)
        val pool = Executors.newFixedThreadPool(2)
        val f1 = pool.submit<Throwable?> { runCatching { row(c1, "update command_pipeline.mt_doc_target set data = '{}' where id = ?", b) }.exceptionOrNull() }
        Thread.sleep(100)
        val f2 = pool.submit<Throwable?> { runCatching { row(c2, "update command_pipeline.mt_doc_target set data = '{}' where id = ?", a) }.exceptionOrNull() }
        val e = f1.get(10, TimeUnit.SECONDS) ?: f2.get(10, TimeUnit.SECONDS)!!
        val loser = if (f1.get() != null) c1 else c2
        Matrix.row("deadlock (two transactions, opposite order)", e, Phase.Execute, loser, "loser's transaction is FAILED; the winner proceeds")
        assertEquals("40P01", (e as SQLException).sqlState)
        c1.rollback(); c2.rollback(); c1.close(); c2.close(); pool.shutdown()
    }

    @Test @Order(10)
    fun lock_timeout() {
        val a = UUID.randomUUID()
        prepareRows("mt_doc_target", a)
        Db.connect().use { holder ->
            holder.autoCommit = false
            row(holder, "select * from command_pipeline.mt_doc_target where id = ? for update", a)
            Db.connect(extra = mapOf("options" to "-c lock_timeout=200")).use { c ->
                c.autoCommit = false
                val e = failing { row(c, "update command_pipeline.mt_doc_target set data = '{}' where id = ?", a) }
                Matrix.row("lock timeout (`lock_timeout`=200ms + held row lock)", e, Phase.Execute, c)
                assertEquals("55P03", (e as SQLException).sqlState)
                c.rollback()
            }
            holder.rollback()
        }
    }

    @Test @Order(11)
    fun serialization_failure() {
        val a = UUID.randomUUID()
        prepareRows("mt_doc_target", a)
        val c1 = Db.connect(); val c2 = Db.connect()
        for (c in listOf(c1, c2)) { c.autoCommit = false; c.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE }
        row(c1, "select * from command_pipeline.mt_doc_target where id = ?", a)
        row(c2, "select * from command_pipeline.mt_doc_target where id = ?", a)
        row(c1, "update command_pipeline.mt_doc_target set data = '{\"v\":1}' where id = ?", a)
        c1.commit()
        val e = failing { row(c2, "update command_pipeline.mt_doc_target set data = '{\"v\":2}' where id = ?", a) }
        Matrix.row("serialization failure (Serializable, conflicting writes)", e, Phase.Execute, c2)
        assertEquals("40001", (e as SQLException).sqlState)
        c2.rollback(); c1.close(); c2.close()
    }

    private fun bigUow(n: Int): UnitOfWork {
        val u = UnitOfWork()
        val payload = "x".repeat(2_000)
        repeat(n) { u.add(UpsertDocument(PipelineStore.TARGET, UUID.randomUUID(), """{"p":"$payload"}""", UUID.randomUUID())) }
        u.build()
        return u
    }

    @Test @Order(12)
    fun connection_cut_mid_batch() {
        val before = Db.scalarLong("select count(*) from command_pipeline.mt_doc_target")
        Db.connect(proxied = true).use { c ->
            c.autoCommit = false
            row(c, "select 1")
            val uow = bigUow(100) // ~200 KB request
            Toxi.resetPeerUpstream(afterBytes = 50_000) // Toxiproxy limit_data: close after 50 KB upstream
            val e = failing { BatchExecutor(Db.dataSource()).executePage(c, uow.pages[0], uow.failures) }
            Toxi.clear()
            val after = Db.scalarLong("select count(*) from command_pipeline.mt_doc_target")
            Matrix.row("connection cut mid-batch (Toxiproxy `limit_data` 50 KB upstream of a ~200 KB composite)", e, Phase.Execute, c,
                "rows committed: ${after - before} (expected 0)")
            assertEquals(before, after)
        }
    }

    @Test @Order(13)
    fun connection_cut_mid_commit_request_lost() {
        val before = Db.scalarLong("select count(*) from command_pipeline.mt_doc_target")
        Db.connect(proxied = true).use { c ->
            c.autoCommit = false
            val uow = bigUow(3)
            BatchExecutor(Db.dataSource()).executePage(c, uow.pages[0], uow.failures)
            Toxi.proxy.toxics().resetPeer("reset", ToxicDirection.UPSTREAM, 0)
            val e = failing { c.commit() }
            Toxi.clear()
            Thread.sleep(300)
            val after = Db.scalarLong("select count(*) from command_pipeline.mt_doc_target")
            Matrix.row("connection cut during `commit()`: COMMIT never reaches the server (`reset_peer` upstream)", e, Phase.Commit, c,
                "rows committed: ${after - before}. Unknown to the client")
        }
    }

    @Test @Order(14)
    fun connection_cut_mid_commit_response_lost() {
        val before = Db.scalarLong("select count(*) from command_pipeline.mt_doc_target")
        Db.connect(proxied = true, extra = mapOf("socketTimeout" to "2")).use { c ->
            c.autoCommit = false
            val uow = bigUow(3)
            BatchExecutor(Db.dataSource()).executePage(c, uow.pages[0], uow.failures)
            Toxi.timeout(ToxicDirection.DOWNSTREAM) // the COMMIT goes up, the answer never comes back
            val e = failing { c.commit() }
            Toxi.clear()
            Thread.sleep(300)
            val after = Db.scalarLong("select count(*) from command_pipeline.mt_doc_target")
            Matrix.row("connection cut during `commit()`: COMMIT ran, the response was lost (`timeout` toxic downstream)", e, Phase.Commit, c,
                "rows committed: ${after - before} (3 = committed although the client saw a failure)")
            assertEquals(before + 3, after) // the reason a commit-phase wire failure is Unknown, never retried
        }
    }

    @Test @Order(15)
    fun statement_after_a_failure_in_the_transaction() {
        Db.connect().use { c ->
            c.autoCommit = false
            val id = UUID.randomUUID()
            row(c, "insert into command_pipeline.mt_doc_target (id, data, mt_version) values (?, '{}', gen_random_uuid())", id)
            val first = failing { row(c, "insert into command_pipeline.mt_doc_target (id, data, mt_version) values (?, '{}', gen_random_uuid())", id) }
            val e = failing { row(c, "select 1") }
            Matrix.row("statement after a failure in the transaction (`25P02`)", e, Phase.Execute, c,
                "cause is the first error (${(first as SQLException).sqlState}): ${e.cause === first}")
            assertEquals("25P02", (e as SQLException).sqlState)
            assertSame(first, e.cause) // pgJDBC chains it (QueryExecutorImpl.receiveErrorResponse initCause)
            c.rollback()
        }
    }

    @Test @Order(16)
    fun failure_after_a_deadlock_guard_intermediate_sync() {
        // pgJDBC estimates 250 bytes per undescribed statement and forces a Sync when the estimate passes 64,000:
        // ~256 statements. Statement 300 fails, after the guard's Sync.
        for (autoCommit in listOf(false, true)) {
            val tag = "guard-${UUID.randomUUID()}"
            val u = UnitOfWork()
            repeat(299) { u.add(RawStatement("insert into command_pipeline.mt_doc_target (id, data, mt_version) values (gen_random_uuid(), ?::jsonb, gen_random_uuid())", "{\"t\":\"$tag\"}")) }
            u.add(RawStatement("insert into no_such_table values (1)"))
            u.build()
            Db.connect().use { c ->
                c.autoCommit = autoCommit
                WireCounter().use { w ->
                    val e = failing { BatchExecutor(Db.dataSource()).executePage(c, u.pages[0], u.failures) }
                    if (!autoCommit) c.rollback()
                    val left = Db.scalarLong("select count(*) from command_pipeline.mt_doc_target where data->>'t' = ?", tag)
                    Matrix.row("failure after the deadlock guard's intermediate Sync (300 statements, autocommit=$autoCommit)", e, Phase.Execute, c,
                        "Syncs sent: ${w.syncs}; rows left after the failure${if (!autoCommit) " + rollback" else ""}: $left")
                    assertTrue(w.syncs.get() >= 2, "the guard did not fire")
                    if (!autoCommit) assertEquals(0, left) else assertTrue(left > 0, "autocommit commits the segment before the guard's Sync")
                }
            }
        }
    }

    @Test @Order(17)
    fun server_restarted_mid_session() {
        Db.connect().use { c ->
            c.autoCommit = false
            row(c, "select 1")
            Db.docker("restart", "-t", "2", Db.container)
            waitForServer()
            val e = failing { row(c, "select 1") }
            Matrix.row("server restarted mid-session (`docker restart`)", e, Phase.Execute, c)
            assertTrue(c.isClosed)
        }
    }

    private fun waitForServer() {
        val deadline = System.nanoTime() + 30_000_000_000
        while (System.nanoTime() < deadline) {
            if (runCatching { Db.connect().use { it.isValid(1) } }.getOrDefault(false)) return
            Thread.sleep(250)
        }
        fail<Unit>("server did not come back")
    }
}
