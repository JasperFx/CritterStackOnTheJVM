package net.jasperfx.marten

import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * #18: `CommandPipeline` is a singleton (one per store, a Spring bean, the aggregate handler workflow's entry point), so
 * concurrent `handle()` calls must not share per-call state. Before the fix every call dispatched its composite's
 * results through the one `StatementResult` of the pipeline's single `BatchExecutor`, so one command could read another
 * command's result set (a wrong version), find its own already consumed or nulled out, or see another statement's count.
 *
 * Spike 2 Q1's shape, with unique amounts, but one stream per virtual thread, so the appends do not conflict and the
 * commands' result dispatches overlap as much as they can.
 */
class SharedPipelineTests {
    companion object {
        @JvmStatic @BeforeAll fun schema() { PipelineStore.reset(); Toxi.clear() }
        const val THREADS = 32
        const val PER_THREAD = 25
        const val ROUNDS = 3
    }

    private class Lane(val stream: UUID) {
        val amounts = ArrayList<Long>()
        val wrongVersions = ArrayList<String>()
    }

    @Test
    fun a_shared_pipeline_survives_concurrent_commands() {
        Db.dataSource(maxPool = 16, connectionTimeoutMs = 10_000).use { ds ->
            val p = PipelineStore.pipeline(ds) // ONE pipeline, shared by every thread
            val next = AtomicLong(1)
            val problems = ArrayList<String>()
            repeat(ROUNDS) { round ->
                val lanes = List(THREADS) { Lane(UUID.randomUUID().also { p.handle(Accounts, Accounts.Open(it)) }) }
                val failures: MutableList<Throwable> = Collections.synchronizedList(ArrayList())
                Executors.newVirtualThreadPerTaskExecutor().use { ex ->
                    for (lane in lanes) ex.submit {
                        for (k in 1..PER_THREAD) {
                            val amount = next.getAndIncrement()
                            try {
                                val r = p.handle(Accounts, Accounts.Deposit(lane.stream, amount))
                                lane.amounts.add(amount)
                                // Open is version 1 and this thread is the stream's only writer, so the n-th committed
                                // deposit must come back as version n + 1.
                                val expected = lane.amounts.size + 1L
                                if (r.version != expected || r.events != 1) lane.wrongVersions.add("deposit $k returned version ${r.version} (expected $expected), events ${r.events}")
                            } catch (e: Throwable) {
                                failures.add(e)
                            }
                        }
                    }
                }
                for (lane in lanes) {
                    val db = Accounts.persisted(lane.stream)
                    val n = lane.amounts.size.toLong()
                    val sum = lane.amounts.sum()
                    if (db.events != n + 1 || db.depositSum != sum || db.distinctAmounts != n || db.version != n + 1 || db.snapshotBalance != sum)
                        problems.add("round $round stream ${lane.stream}: committed $n (sum $sum), database $db")
                    if (lane.wrongVersions.isNotEmpty()) problems.add("round $round stream ${lane.stream}: ${lane.wrongVersions.take(3)}")
                }
                val byType = failures.groupingBy { "${it.javaClass.simpleName}: ${it.message?.take(80)}" }.eachCount()
                if (failures.isNotEmpty()) problems.add("round $round: ${failures.size} commands failed: $byType")
                Results.line("issue-18", "round $round, $THREADS virtual threads x $PER_THREAD deposits through one pipeline (one stream each): " +
                    "${THREADS * PER_THREAD - failures.size} committed, ${failures.size} failed, ${lanes.sumOf { it.wrongVersions.size }} wrong versions returned.")
            }
            assertTrue(problems.isEmpty(), problems.take(10).joinToString("\n"))
        }
    }
}
