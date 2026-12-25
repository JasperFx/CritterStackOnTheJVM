package net.jasperfx.marten

import net.jasperfx.ConcurrencyException
import net.jasperfx.weasel.*

import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.sql.Connection
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Spike 2 step 0-1 (Q1): the aggregate handler pipeline in owned mode, and handler-level retry under contention. */
@TestMethodOrder(MethodOrderer.MethodName::class)
class HandlerRetryTests {
    companion object {
        @JvmStatic @BeforeAll fun schema() { PipelineStore.reset(); Toxi.clear() }
        const val THREADS = 16
        const val PER_THREAD = 25
    }

    private fun open(p: CommandPipeline): UUID = UUID.randomUUID().also { p.handle(Accounts, Accounts.Open(it)) }

    @Test
    fun a_command_loads_in_one_round_trip_and_appends_in_one() {
        Db.dataSource(maxPool = 2).use { ds ->
            val p = PipelineStore.pipeline(ds)
            val stream = open(p)
            p.handle(Accounts, Accounts.Deposit(stream, 10)) // warm
            WireCounter().use { w ->
                val r = p.handle(Accounts, Accounts.Deposit(stream, 5))
                assertEquals(3, r.version)
                val syncs = w.lines.count { it.startsWith("FE=> Sync") }
                Results.line("s2-q1", "One command (owned mode, warm pool): ${w.syncs} Syncs = load composite (BEGIN piggybacked) + append composite + COMMIT${if (syncs > 3) " + Hikari's isValid probe" else ""}.")
                assertTrue(w.syncs.get() in 3..4, w.lines.joinToString("\n"))
            }
            val persisted = Accounts.persisted(stream)
            assertEquals(15, persisted.snapshotBalance); assertEquals(3, persisted.version)
        }
    }

    @Test
    fun a_refused_command_is_not_re_run() {
        Db.dataSource(maxPool = 2).use { ds ->
            val p = PipelineStore.pipeline(ds)
            val stream = open(p)
            val e = assertThrows(Accounts.InsufficientFunds::class.java) { p.handle(Accounts, Accounts.Withdraw(stream, 1)) }
            assertTrue(e.message!!.contains("balance"))
            assertEquals(1, Accounts.persisted(stream).events)
        }
    }

    class Outcomes {
        val successes: MutableList<Long> = Collections.synchronizedList(ArrayList())
        val failures: MutableList<Throwable> = Collections.synchronizedList(ArrayList())
        val attempts: MutableList<Int> = Collections.synchronizedList(ArrayList())
        val latenciesUs: MutableList<Long> = Collections.synchronizedList(ArrayList())
        var wallMs = 0L
    }

    private fun hammer(p: CommandPipeline, stream: UUID): Outcomes {
        val out = Outcomes()
        val next = AtomicLong(1)
        val t0 = System.nanoTime()
        Executors.newVirtualThreadPerTaskExecutor().use { ex ->
            repeat(THREADS) {
                ex.submit {
                    repeat(PER_THREAD) {
                        val amount = next.getAndIncrement()
                        val s = System.nanoTime()
                        try {
                            val r = p.handle(Accounts, Accounts.Deposit(stream, amount))
                            out.successes.add(amount); out.attempts.add(r.attempts)
                        } catch (e: Throwable) { out.failures.add(e) }
                        out.latenciesUs.add((System.nanoTime() - s) / 1000)
                    }
                }
            }
        }
        out.wallMs = (System.nanoTime() - t0) / 1_000_000
        return out
    }

    /** A conflict surfaced after the attempt budget: 40001, MT003 or the translated domain exceptions. */
    private fun isConflict(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            if (t is ConcurrentUpdateException || t is ConcurrencyException) return true
            if (t is org.postgresql.util.PSQLException && (t.sqlState == "40001" || t.sqlState == "MT003")) return true
            t = t.cause
        }
        return false
    }

    private fun pct(xs: List<Long>, p: Double) = xs.sorted().let { if (it.isEmpty()) 0 else it[((it.size - 1) * p).toInt()] }

    private val isoNames = mapOf(Connection.TRANSACTION_READ_COMMITTED to "ReadCommitted", Connection.TRANSACTION_REPEATABLE_READ to "RepeatableRead", Connection.TRANSACTION_SERIALIZABLE to "Serializable")
    @Volatile private var header = false

    /** Runs one scenario and records a row. Returns (lostUpdate, outcomes). */
    private fun scenario(label: String, options: PipelineOptions, unsafeReplay: Boolean = false): Pair<Boolean, Outcomes> {
        if (!header) {
            header = true
            Results.line("s2-q1", "\n$THREADS virtual threads x $PER_THREAD deposits on ONE stream (400 commands, unique amounts), Hikari pool 16.\n")
            Results.line("s2-q1", "| scenario | isolation | fetch | expected version | committed | failed | events = committed | snapshot = sum of committed | lost update | attempts mean / max | p50 / p99 latency | wall |")
            Results.line("s2-q1", "|---|---|---|---|---|---|---|---|---|---|---|---|")
        }
        Db.dataSource(maxPool = 16, connectionTimeoutMs = 10_000).use { ds ->
            val p = PipelineStore.pipeline(ds, options)
            p.unsafeReplay = unsafeReplay
            val stream = open(PipelineStore.pipeline(ds))
            val out = hammer(p, stream)
            val db = Accounts.persisted(stream)
            val committedSum = out.successes.sum()
            val eventsOk = db.events - 1 == out.successes.size.toLong() && db.depositSum == committedSum && db.distinctAmounts == out.successes.size.toLong()
            val snapshotOk = db.snapshotBalance == committedSum
            val lost = !eventsOk || !snapshotOk
            val failedBy = out.failures.groupingBy { it.javaClass.simpleName }.eachCount().entries.joinToString { "${it.value} ${it.key}" }.ifEmpty { "0" }
            Results.line("s2-q1", "| $label | ${isoNames[options.isolation]} | ${if (options.exclusive) "for update" else "optimistic"} | ${if (options.optimistic) "yes" else "no"} | ${out.successes.size} | $failedBy | ${if (eventsOk) "yes" else "**no** (${db.events - 1} events, sum ${db.depositSum})"} | ${if (snapshotOk) "yes" else "**no** (${db.snapshotBalance} vs $committedSum)"} | ${if (lost) "**YES**" else "no"} | ${"%.2f".format(out.attempts.average())} / ${out.attempts.maxOrNull()} | ${pct(out.latenciesUs, .5) / 1000.0} / ${pct(out.latenciesUs, .99) / 1000.0} ms | ${out.wallMs} ms |")
            return lost to out
        }
    }

    @Test
    fun q1_handler_rerun_loses_no_update_at_any_isolation_level() {
        for (iso in listOf(Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE)) {
            for (exclusive in listOf(false, true)) {
                val (lost, out) = scenario("handler re-run", PipelineOptions.builder().isolation(iso).exclusive(exclusive).build())
                assertFalse(lost, "lost update at ${isoNames[iso]} exclusive=$exclusive")
                // Every failure is a surfaced conflict after the attempt budget, never an unknown outcome.
                assertTrue(out.failures.all { isConflict(it) }, out.failures.take(3).toString())
                if (iso == Connection.TRANSACTION_READ_COMMITTED && exclusive) assertEquals(1, out.attempts.max(), "exclusive fetch at ReadCommitted should never conflict")
            }
        }
    }

    @Test
    fun q1_negative_control_replaying_the_built_batch_on_40001_loses_updates() {
        // #5528: state decided from the DOCUMENT (the inline snapshot), written without a version check, the append
        // without an expected version, Serializable, and the BUILT batch replayed on 40001 in a new transaction.
        val doc = PipelineOptions.builder().isolation(Connection.TRANSACTION_SERIALIZABLE).optimistic(false).stateFromSnapshot(true).build()
        val (lost, _) = scenario("**document state, batch replay of 40001** (#5528)", doc.toBuilder().rerun(RerunMode.BatchReplay).build(), unsafeReplay = true)
        assertTrue(lost, "the negative control should lose updates")
        // Marten's actual behaviour: 40001 is not replayed. No lost update, but the conflicts surface to the caller.
        val (lost2, out2) = scenario("document state, batch replay, 40001 refused (Marten)", doc.toBuilder().rerun(RerunMode.BatchReplay).build())
        assertFalse(lost2); assertTrue(out2.failures.isNotEmpty())
        // The same unversioned writes with handler re-run: Serializable detects, the re-run reads fresh state.
        val (lost3, _) = scenario("document state, handler re-run", doc)
        assertFalse(lost3)
        // ...but at ReadCommitted nothing detects it: the expected version is what makes ReadCommitted safe.
        val (lost4, _) = scenario("document state, handler re-run", doc.toBuilder().isolation(Connection.TRANSACTION_READ_COMMITTED).build())
        assertTrue(lost4, "ReadCommitted without an expected version should lose updates (the control for the control)")
    }
}
