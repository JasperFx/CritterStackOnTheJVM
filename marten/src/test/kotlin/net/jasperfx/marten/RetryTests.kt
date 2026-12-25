package net.jasperfx.marten

import net.jasperfx.weasel.*

import eu.rekawek.toxiproxy.model.ToxicDirection
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.postgresql.util.PSQLException
import java.io.PrintWriter
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import javax.sql.DataSource

/** Step 4: the retry loop against real failures (Q4). Parity first; the beyond-Marten rules behind WriteRetryRules. */
@TestMethodOrder(MethodOrderer.MethodName::class)
class RetryTests {
    companion object {
        @JvmStatic @BeforeAll fun schema() { PipelineStore.reset(); Toxi.clear() }
        @JvmStatic @AfterAll fun cleanup() = Toxi.clear()
    }

    @AfterEach fun clear() = Toxi.clear()

    private fun count(sql: String, vararg parameters: Any?) = Db.scalarLong(sql, *parameters)
    private val lockTimeout = mapOf("options" to "-c lock_timeout=300")

    private fun seedRow(): UUID = UUID.randomUUID().also { id ->
        Db.exec("insert into command_pipeline.mt_doc_target (id, data, mt_version) values (?, '{}', gen_random_uuid())", id)
    }

    /** Hold a row lock in another connection until [release] is called. */
    private class RowLock(id: UUID) : AutoCloseable {
        val c: Connection = Db.connect().also { it.autoCommit = false; Db.execOn(it, "select * from command_pipeline.mt_doc_target where id = ? for update", id) }
        fun release() { if (!c.isClosed) { c.rollback(); c.close() } }
        override fun close() = release()
    }

    /** Counts configureCommand / postprocess calls, and fails postprocess on the first [failTimes] calls. */
    private class Flaky(val id: UUID, var failTimes: Int) : StorageOperation {
        var configured = 0; var postprocessed = 0
        override fun configureCommand(builder: CommandBuilder) {
            configured++
            builder.appendTemplate("insert into command_pipeline.mt_doc_target (id, data, mt_version) values (?, '{}', gen_random_uuid())"); builder.bindUuid(id)
        }
        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            postprocessed++
            if (failTimes-- > 0) failures.add(CommandException("postprocess hiccup", null))
        }
    }

    @Test
    fun retry_mechanism_configure_once_postprocess_per_attempt() {
        // CoreTests/retry_mechanism.cs: an operation whose postprocess fails once is replayed from the same build.
        val id = UUID.randomUUID()
        val op = Flaky(id, failTimes = 1)
        val exec = BatchExecutor(Db.dataSource(), RetryPolicy(baseDelayMs = 1))
        exec.execute(UnitOfWork().add(op))
        assertEquals(1, op.configured); assertEquals(2, op.postprocessed); assertEquals(2, exec.lastAttempts)
        assertEquals(1, count("select count(*) from command_pipeline.mt_doc_target where id = ?", id))
    }

    @Test
    fun write_delays_are_50_100_200_ms_and_four_attempts_at_most() {
        val delays = ArrayList<Long>()
        val op = Flaky(UUID.randomUUID(), failTimes = 10)
        val exec = BatchExecutor(Db.dataSource(), RetryPolicy(sleeper = { delays.add(it) }))
        assertThrows(CommandException::class.java) { exec.execute(UnitOfWork().add(op)) }
        assertEquals(listOf(50L, 100L, 200L), delays); assertEquals(4, exec.lastAttempts); assertEquals(1, op.configured)
    }

    @Test
    fun a_lock_timeout_is_replayed_on_a_new_connection_and_transaction_with_the_same_batch_and_events() {
        // Bug_5262_retry_loses_events + pooled_event_bdata_survives_a_retry: the retried batch still writes every
        // event, because rentals live as long as the unit of work, not the attempt.
        val locked = seedRow()
        val holder = RowLock(locked)
        val stream = UUID.randomUUID()
        val uow = UnitOfWork()
        uow.add(OptimisticUpdate(PipelineStore.TARGET, locked, """{"v":2}""", UUID.randomUUID(), UUID.randomUUID()).let { RawStatement("update command_pipeline.mt_doc_target set data = '{\"v\":2}' where id = ?", locked) })
        val append = Fixtures.quickAppend(uow, stream, 4, null)
        uow.add(append)
        val backends = HashSet<Int>()
        val tap = PhaseTap(Db.dataSource(extra = lockTimeout)) { phase, attempt, c ->
            if (phase == Phase.Begin) c!!.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { it.next(); backends.add(it.getInt(1)) } }
            if (phase == Phase.Acquire && attempt == 2) holder.release()
        }
        val exec = BatchExecutor(tap, RetryPolicy(baseDelayMs = 10)).also { it.observer = tap }
        exec.execute(uow)
        assertEquals(2, exec.lastAttempts)
        assertEquals(Outcome.RolledBack, exec.lastOutcome)
        assertEquals(4, count("select count(*) from command_pipeline.mt_events where stream_id = ?", stream))
        assertEquals(4, count("select version from command_pipeline.mt_streams where id = ?", stream))
        assertEquals(listOf(1L, 2L, 3L, 4L), append.versions.take(4))
        assertEquals(5, uow.rentals.outstanding) // still rented: the append's ids, types, class names, bodies and timestamps
        uow.reset()
        assertEquals(0, uow.rentals.outstanding)
        Results.line("q4", "55P03 on attempt 1, replayed: 2 attempts, each on a fresh pool checkout and a new transaction (${backends.size} distinct backend pid(s): Hikari may hand back the same physical connection), 4/4 events written, rentals released once after the unit of work.")
    }

    @Test
    fun releasing_rentals_between_attempts_would_send_empty_arrays() {
        // The negative of the above, i.e. why #5262 moved the release: a released rental reports count 0.
        val locked = seedRow()
        val holder = RowLock(locked)
        val stream = UUID.randomUUID()
        val uow = UnitOfWork()
        uow.add(RawStatement("update command_pipeline.mt_doc_target set data = '{}' where id = ?", locked))
        uow.add(Fixtures.quickAppend(uow, stream, 3, null))
        val exec = BatchExecutor(Db.dataSource(extra = lockTimeout), RetryPolicy(baseDelayMs = 10))
        exec.observer = PhaseHooks.phases { phase, attempt -> if (phase == Phase.Acquire && attempt == 2) { holder.release(); uow.rentals.releaseAll() } }
        // The store's own append reads the function's answer against the events it holds, so the loss is a failure
        // of the save and not a silent one, as it was on the spike's append, which read whatever came back.
        val failure = assertThrows(CommandException::class.java) { exec.execute(uow) }
        assertTrue(failure.message!!.contains("returned 1 values for 3 events"), failure.message)
        assertEquals(0, count("select count(*) from command_pipeline.mt_events where stream_id = ?", stream)) // nothing written
    }

    @Test
    fun bug_5262_a_batch_timeout_rolls_everything_back_parity_runs_once_default_replays_once() {
        // Against a RESPONSIVE server: the statement is slow, the client times out, the backend keeps running it.
        for ((rules, expectedAttempts) in listOf(WriteRetryRules.MartenParity to 1, WriteRetryRules.Default to 2)) {
            val id = UUID.randomUUID()
            val uow = UnitOfWork()
                .add(UpsertDocument(PipelineStore.TARGET, id, "{}", UUID.randomUUID()))
                .add(RawStatement("select pg_sleep(2)", expectRows = true))
            val exec = BatchExecutor(Db.dataSource(extra = mapOf("socketTimeout" to "1")), RetryPolicy(baseDelayMs = 1, rules = rules))
            val t0 = System.nanoTime()
            val e = assertThrows(CommandException::class.java) { exec.execute(uow) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals(expectedAttempts, exec.lastAttempts)
            assertEquals(if (rules === WriteRetryRules.MartenParity) Outcome.Unknown else Outcome.DiedUncommitted, exec.lastOutcome)
            assertTrue(e.cause!!.cause is java.net.SocketTimeoutException)
            Thread.sleep(2_500) // let the zombie backends finish their sleeps and discover the dead sockets
            assertEquals(0, count("select count(*) from command_pipeline.mt_doc_target where id = ?", id))
            Results.line("q4", "Slow batch (pg_sleep 2 s, socketTimeout 1 s), ${if (rules === WriteRetryRules.MartenParity) "parity" else "default"}: attempts=${exec.lastAttempts}, failed after $ms ms, rows=0. A timeout before commit gets ONE replay by default (each costs another socketTimeout).")
        }
    }

    @Test
    fun beyond_marten_killed_backends_before_commit_use_the_whole_budget_and_commit_exactly_once() {
        // The matrix's 57P01 + nextException 08006 shape, before commit(): provably uncommitted. Kill the backend on
        // attempts 1 and 2; attempt 3 commits.
        val id = UUID.randomUUID()
        val tap = PhaseTap(Db.dataSource()) { phase, attempt, c ->
            if (phase == Phase.Execute && attempt <= 2) {
                val pid = c!!.unwrap(org.postgresql.PGConnection::class.java).backendPID
                Db.exec("select pg_terminate_backend(?)", pid); Thread.sleep(100)
            }
        }
        val exec = BatchExecutor(tap, RetryPolicy(baseDelayMs = 10)).also { it.observer = tap }
        exec.execute(UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, id, "{}", UUID.randomUUID())))
        assertEquals(3, exec.lastAttempts)
        assertEquals(1, count("select count(*) from command_pipeline.mt_doc_target where id = ?", id))
        Results.line("q4", "Backend killed (57P01) before commit on attempts 1 and 2, default rules: committed on attempt 3, rows=1.")
    }

    @Test @Tag("disruptive") // adds Toxiproxy toxics, shared across lanes
    fun beyond_marten_a_pool_that_cannot_connect_is_retried_because_nothing_was_sent() {
        for (rules in listOf(WriteRetryRules.MartenParity, WriteRetryRules.Default)) {
            Db.dataSource(proxied = true, maxPool = 1, connectionTimeoutMs = 400).use { ds ->
                Toxi.proxy.disable()
                val id = UUID.randomUUID()
                val exec = BatchExecutor(ds, RetryPolicy(baseDelayMs = 50, rules = rules))
                exec.observer = PhaseHooks.phases { phase, attempt -> if (phase == Phase.Acquire && attempt == 2) Toxi.proxy.enable() }
                val r = runCatching { exec.execute(UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, id, "{}", UUID.randomUUID()))) }
                Toxi.proxy.enable()
                val rows = count("select count(*) from command_pipeline.mt_doc_target where id = ?", id)
                Results.line("q4", "Pool cannot connect (proxy disabled for attempt 1; Hikari timeout carrying 08001), ${if (rules === WriteRetryRules.MartenParity) "parity" else "default"}: ${if (r.isSuccess) "committed" else "failed"}, attempts=${exec.lastAttempts}, outcome=${exec.lastOutcome}, rows=$rows")
                if (rules === WriteRetryRules.MartenParity) { assertTrue(r.isFailure); assertEquals(0, rows) }
                else { assertTrue(r.isSuccess, r.exceptionOrNull()?.toString()); assertEquals(2, exec.lastAttempts); assertEquals(1, rows) }
            }
        }
    }

    @Test
    fun bug_5528_writes_at_repeatable_read_or_above_are_attempted_once() {
        for ((iso, expected) in listOf(Connection.TRANSACTION_SERIALIZABLE to 1, Connection.TRANSACTION_REPEATABLE_READ to 1, Connection.TRANSACTION_READ_COMMITTED to 2)) {
            val op = Flaky(UUID.randomUUID(), failTimes = 1)
            val exec = BatchExecutor(Db.dataSource(), RetryPolicy(baseDelayMs = 1), isolation = iso)
            runCatching { exec.execute(UnitOfWork().add(op)) }
            assertEquals(expected, exec.lastAttempts, "isolation $iso")
        }
    }

    @Test
    fun bug_5603_before_commit_runs_per_attempt_after_commit_once_after_the_durable_commit() {
        var before = 0; var after = 0; var committedWhenAfterRan = -1L
        val id = UUID.randomUUID()
        val p = object : TransactionParticipant {
            override fun beforeCommit(connection: Connection) { before++ }
            override fun afterCommit() { after++; committedWhenAfterRan = Db.scalarLong("select count(*) from command_pipeline.mt_doc_target where id = ?", id) }
        }
        // Fail at commit time on attempt 1 with a retryable failure that happens after beforeCommit.
        val exec = BatchExecutor(Db.dataSource(), RetryPolicy(baseDelayMs = 1))
        exec.observer = PhaseHooks.phases { phase, attempt -> if (phase == Phase.Commit && attempt == 1) throw CommandException("hook: fail before COMMIT is sent", null) }
        exec.execute(UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, id, "{}", UUID.randomUUID())), listOf(p))
        assertEquals(2, before); assertEquals(1, after); assertEquals(1, committedWhenAfterRan)
    }

    // ---------------- caller-owned transaction (baseline §4.7 suspected Marten bug) ----------------

    @Test
    fun a_caller_owned_transaction_hit_by_a_retryable_error_is_attempted_once_and_later_commands_report_the_first_cause() {
        val locked = seedRow()
        RowLock(locked).use { _ ->
            Db.connect(extra = lockTimeout).use { c ->
                val tx = CallerOwnedTransaction(c)
                val exec = BatchExecutor(Db.dataSource(), RetryPolicy(baseDelayMs = 1))
                val first = assertThrows(CommandException::class.java) {
                    exec.executeOn(tx, UnitOfWork().add(RawStatement("update command_pipeline.mt_doc_target set data = '{}' where id = ?", locked)))
                }
                assertEquals("55P03", (first.cause as PSQLException).sqlState)
                assertEquals(1, exec.lastAttempts)          // Marten (inferred): 4, each ending in "transaction unusable"
                assertEquals(Outcome.RolledBack, exec.lastOutcome) // retryable in itself; refused because we cannot replace the transaction
                // The library did not roll back the caller's transaction (statement 20): it is still FAILED.
                val state = runCatching { c.createStatement().use { it.execute("select 1") } }.exceptionOrNull() as PSQLException
                assertEquals("25P02", state.sqlState)
                // The next unit of work on it reports the FIRST failure, not a bare 25P02 (#5578/#5583).
                val next = assertThrows(SessionTransactionUnusableException::class.java) {
                    exec.executeOn(tx, UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, UUID.randomUUID(), "{}", UUID.randomUUID())))
                }
                assertSame(first, next.cause)
                c.rollback()
            }
        }
    }

    @Test
    fun a_naive_port_that_retried_the_caller_owned_transaction_would_still_stop_after_two_attempts_on_the_jvm() {
        // What Marten's shape (retry with ownsTransaction ignored) would do here: attempt 2 hits 25P02 chained to the
        // 55P03, and 25P02 is not on the allowlist, so the walk says Deterministic. Marten's .NET graph instead wraps
        // the first cause directly in SessionTransactionUnusableException, which the walk classifies RolledBack again.
        val locked = seedRow()
        RowLock(locked).use { _ ->
            Db.connect(extra = lockTimeout).use { c ->
                c.autoCommit = false
                val ctx = AttemptContext().also { it.reset(ownsTransaction = true) }
                val page = UnitOfWork().add(RawStatement("update command_pipeline.mt_doc_target set data = '{}' where id = ?", locked)).also { it.build() }.pages[0]
                val exec = BatchExecutor(Db.dataSource())
                runCatching { RetryPolicy(baseDelayMs = 1).runWrite(ctx) { ctx.phase = Phase.Execute; exec.executePage(c, page, ArrayList()) } }
                assertEquals(2, ctx.attempts)
                assertEquals(Outcome.Deterministic, ctx.lastOutcome)
                Results.line("q4", "Caller-owned transaction + 55P03: the library makes 1 attempt (lifetime gate). A naive port that ignored the lifetime would stop at attempt 2 (25P02 chained to 55P03 is Deterministic). Marten on .NET (inferred, baseline §4.7): 4 attempts.")
                c.rollback()
            }
        }
    }

    @Test
    fun bug_5577_a_broken_caller_owned_connection_is_reported_never_silently_reopened() {
        Db.connect().use { c ->
            val tx = CallerOwnedTransaction(c)
            val exec = BatchExecutor(Db.dataSource())
            exec.executeOn(tx, UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, UUID.randomUUID(), "{}", UUID.randomUUID())))
            val pid = c.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }
            Db.exec("select pg_terminate_backend(?)", pid); Thread.sleep(200)
            val first = assertThrows(CommandException::class.java) {
                exec.executeOn(tx, UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, UUID.randomUUID(), "{}", UUID.randomUUID())))
            }
            assertTrue(c.isClosed)
            val next = assertThrows(SessionTransactionUnusableException::class.java) {
                exec.executeOn(tx, UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, UUID.randomUUID(), "{}", UUID.randomUUID())))
            }
            assertSame(first, next.cause)
        }
    }

    // ---------------- beyond Marten: fault-injection proof ----------------

    @Test
    fun beyond_marten_pool_exhaustion_is_retried_because_nothing_was_sent() {
        for (rules in listOf(WriteRetryRules.MartenParity, WriteRetryRules.BeyondMarten)) {
            Db.dataSource(maxPool = 1, connectionTimeoutMs = 300).use { ds ->
                val held = ds.connection
                val releaser = Executors.newSingleThreadScheduledExecutor()
                releaser.schedule({ held.close() }, 450, TimeUnit.MILLISECONDS)
                val id = UUID.randomUUID()
                val exec = BatchExecutor(ds, RetryPolicy(baseDelayMs = 50, rules = rules))
                val t0 = System.nanoTime()
                val r = runCatching { exec.execute(UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, id, "{}", UUID.randomUUID()))) }
                val ms = (System.nanoTime() - t0) / 1_000_000
                releaser.shutdown(); releaser.awaitTermination(2, TimeUnit.SECONDS)
                val rows = count("select count(*) from command_pipeline.mt_doc_target where id = ?", id)
                Results.line("q4", "Pool exhaustion (max=1, connectionTimeout=300ms, held 450ms), ${if (rules.retryNotStarted) "beyond-Marten" else "parity"}: ${if (r.isSuccess) "committed" else "failed: " + r.exceptionOrNull()!!.javaClass.simpleName}, attempts=${exec.lastAttempts}, rows=$rows, ${ms} ms")
                if (rules.retryNotStarted) { assertTrue(r.isSuccess); assertEquals(2, exec.lastAttempts); assertEquals(1, rows) }
                else { assertTrue(r.isFailure); assertEquals(1, exec.lastAttempts); assertEquals(0, rows) }
            }
        }
    }

    @Test @Tag("disruptive") // adds Toxiproxy toxics, shared across lanes
    fun beyond_marten_a_connection_cut_mid_batch_before_commit_is_replayed_exactly_once() {
        for (rules in listOf(WriteRetryRules.MartenParity, WriteRetryRules.BeyondMarten)) {
            val payload = "x".repeat(2_000)
            val uow = UnitOfWork()
            val ids = List(60) { UUID.randomUUID() }
            ids.forEach { uow.add(UpsertDocument(PipelineStore.TARGET, it, """{"p":"$payload"}""", UUID.randomUUID())) }
            val exec = BatchExecutor(Db.dataSource(proxied = true), RetryPolicy(baseDelayMs = 10, rules = rules))
            exec.observer = PhaseHooks.phases { phase, attempt ->
                if (phase == Phase.Execute && attempt == 1) Toxi.resetPeerUpstream(afterBytes = 30_000)
                if (phase == Phase.Acquire && attempt == 2) Toxi.clear()
            }
            val r = runCatching { exec.execute(uow) }
            Toxi.clear()
            val rows = count("select count(*) from command_pipeline.mt_doc_target where id = any(?)", ids.toTypedArray())
            Results.line("q4", "Connection cut mid-batch (limit_data 30 KB of ~125 KB), ${if (rules.retryDiedBeforeCommit) "beyond-Marten" else "parity"}: ${if (r.isSuccess) "committed" else "failed"}, attempts=${exec.lastAttempts}, outcome=${exec.lastOutcome}, rows=$rows/60")
            if (rules.retryDiedBeforeCommit) { assertTrue(r.isSuccess, r.exceptionOrNull()?.toString()); assertEquals(60, rows) }
            else { assertTrue(r.isFailure); assertEquals(0, rows) }
        }
    }

    @Test @Tag("disruptive") // adds Toxiproxy toxics, shared across lanes
    fun beyond_marten_a_commit_phase_failure_is_never_replayed() {
        // The step-3 measurement: COMMIT ran, the response was lost. Replaying would write twice.
        val id = UUID.randomUUID()
        val exec = BatchExecutor(Db.dataSource(proxied = true, extra = mapOf("socketTimeout" to "1")), RetryPolicy(baseDelayMs = 10, rules = WriteRetryRules.BeyondMarten))
        exec.observer = PhaseHooks.phases { phase, attempt -> if (phase == Phase.Commit && attempt == 1) Toxi.timeout(ToxicDirection.DOWNSTREAM) }
        val r = runCatching { exec.execute(UnitOfWork().add(UpsertDocument(PipelineStore.TARGET, id, "{}", UUID.randomUUID()))) }
        Toxi.clear()
        assertTrue(r.isFailure)
        assertEquals(1, exec.lastAttempts)
        assertEquals(Outcome.Unknown, exec.lastOutcome)
        Thread.sleep(200)
        assertEquals(1, count("select count(*) from command_pipeline.mt_doc_target where id = ?", id)) // it DID commit
    }

    /** Attempt 1 goes through the proxy, later attempts go direct: a partition the replay can route around. */
    private class SplitDataSource(val first: DataSource, val rest: DataSource) : DataSource {
        var calls = 0
        override fun getConnection(): Connection = if (calls++ == 0) first.connection else rest.connection
        override fun getConnection(u: String?, p: String?) = connection
        override fun getLogWriter(): PrintWriter? = null
        override fun setLogWriter(out: PrintWriter?) {}
        override fun setLoginTimeout(seconds: Int) {}
        override fun getLoginTimeout() = 0
        override fun getParentLogger(): Logger = Logger.getGlobal()
        override fun <T : Any?> unwrap(iface: Class<T>?): T = throw UnsupportedOperationException()
        override fun isWrapperFor(iface: Class<*>?) = false
    }

    @Test @Tag("disruptive") // disconnects and restarts the spike-toxiproxy container
    fun beyond_marten_residual_risk_the_zombie_backend_holds_row_locks_until_the_server_ends_it() {
        // A true partition: the composite reached the server and ran (row lock taken), then the network between the
        // client side and the server vanished WITHOUT a FIN (docker network disconnect of the proxy container; a
        // Toxiproxy toxic cannot model this, it closes the upstream when the client goes away). The client's
        // socketTimeout fires at Phase.Execute => DiedUncommitted. The old backend sits IDLE IN TRANSACTION holding the
        // lock until the SERVER ends it. The replay goes by another route (the direct port).
        Results.line("q4-zombie", "| zombie bound (server side, on the partitioned session) | zombie seen idle in transaction | replay outcome | attempts | time to commit | rows (expected 1) |")
        Results.line("q4-zombie", "|---|---|---|---|---|---|")
        val net = Db.network
        for ((label, zombieOpts, bounded) in listOf(
            Triple("none (each replay has lock_timeout=300ms)", "", false),
            Triple("idle_in_transaction_session_timeout=1500ms", "-c idle_in_transaction_session_timeout=1500", true),
            // Keepalives do not fire while the backend has unacknowledged data in its send buffer (the results it
            // sent into the partition); retransmission is governed by tcp_user_timeout instead.
            Triple("tcp_keepalives idle=1s interval=1s count=2", "-c tcp_keepalives_idle=1 -c tcp_keepalives_interval=1 -c tcp_keepalives_count=2", false),
            Triple("tcp_user_timeout=1500ms", "-c tcp_user_timeout=1500", true),
        )) {
            val target = seedRow()
            val props = HashMap(mapOf("socketTimeout" to "3"))
            if (zombieOpts.isNotEmpty()) props["options"] = zombieOpts
            val proxied = Db.dataSource(proxied = true, extra = props)
            val direct = Db.dataSource(extra = lockTimeout)
            var zombiePid = -1
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            val tap = PhaseTap(SplitDataSource(proxied, direct)) { phase, attempt, c ->
                if (phase == Phase.Begin && attempt == 1) {
                    zombiePid = c!!.createStatement().use { s -> s.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }
                    c.commit()
                }
                if (phase == Phase.Execute && attempt == 1) scheduler.schedule({ Db.docker("network", "disconnect", net, "spike-toxiproxy") }, 100, TimeUnit.MILLISECONDS)
            }
            val exec = BatchExecutor(tap, RetryPolicy(maxAttempts = 4, baseDelayMs = 400, rules = WriteRetryRules.BeyondMarten)).also { it.observer = tap }
            val marker = UUID.randomUUID()
            val uow = UnitOfWork()
                .add(RawStatement("update command_pipeline.mt_doc_target set data = ?::jsonb where id = ?", "{\"m\":\"$marker\"}", target))
                .add(UpsertDocument(PipelineStore.TARGET, marker, "{}", UUID.randomUUID()))
                .add(RawStatement("select pg_sleep(1.2)", expectRows = true))
            var sawZombie = false
            val watcher = scheduler.scheduleAtFixedRate({
                if (zombiePid > 0 && Db.scalarLong("select count(*) from pg_stat_activity where pid = ? and state = 'idle in transaction'", zombiePid) == 1L) sawZombie = true
            }, 1500, 200, TimeUnit.MILLISECONDS)
            val t0 = System.nanoTime()
            val r = runCatching { exec.execute(uow) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            watcher.cancel(false); scheduler.shutdown(); scheduler.awaitTermination(5, TimeUnit.SECONDS)
            val rows = count("select count(*) from command_pipeline.mt_doc_target where id = ?", marker)
            val failure = r.exceptionOrNull()
            Results.line("q4-zombie", "| $label | $sawZombie | ${if (r.isSuccess) "committed" else "failed: " + ((failure?.cause as? PSQLException)?.sqlState ?: failure)} | ${exec.lastAttempts} | $ms ms | $rows |")
            // Clean up: end any zombie, restore the proxy.
            if (zombiePid > 0) Db.exec("select pg_terminate_backend(?)", zombiePid)
            Db.docker("network", "connect", net, "spike-toxiproxy")
            Db.docker("restart", "-t", "1", "spike-toxiproxy")
            proxied.close(); direct.close()
            assertTrue(sawZombie, "the partition did not leave a zombie; the measurement is void")
            assertTrue(rows <= 1, "never twice")
            if (!bounded) assertTrue(r.isFailure, "without a bound the replay can only fail on the zombie's locks")
            else { assertTrue(r.isSuccess, failure.toString()); assertEquals(1, rows) }
        }
        waitForProxy()
    }

    private fun waitForProxy() {
        val deadline = System.nanoTime() + 20_000_000_000
        while (System.nanoTime() < deadline) {
            if (runCatching { Db.connect(proxied = true).use { it.isValid(1) } }.getOrDefault(false)) return
            Thread.sleep(250)
        }
    }
}
