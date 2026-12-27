package net.jasperfx.spikes.sequences

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventAppendMode
import net.jasperfx.marten.DocumentSession
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Collections
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * #54: which failed saves leave sequence numbers nobody knows, and which of them each [Way] of sending the save closes.
 * Each cell is a real save: the store's session, its retry rules, its transaction and its tombstones; only the sending
 * of the page is replaced. The schemas are `spike_sequences_*`.
 */
class UnknownSequenceTests {
    private val pool: HikariDataSource = Db.dataSource(maxPool = 32)

    @AfterEach
    fun close() = pool.close()

    /** One kind of failed save. */
    private class Refusal(val name: String, val timeout: Duration? = null, val save: (Bench, DocumentSession, UUID, UUID) -> Unit)

    private fun pick(n: Int = 1) = ItemPicked("x", n)

    private val refusals = listOf(
        Refusal("second stream at another version (MT003)") { _, s, one, two -> s.events.append(one, pick(), pick()); s.events.appendExpectingVersion(two, 9, pick()) },
        Refusal("start of a stored stream behind an append") { _, s, one, _ -> s.events.append(one, pick(), pick()); s.events.startStream(one, pick()) },
        Refusal("unique index of a document (23505)") { _, s, one, _ -> s.events.append(one, pick(), pick()); s.store(Parcel(title = "taken")) },
        Refusal("queued SQL (22012)") { _, s, one, _ -> s.events.append(one, pick(), pick()); s.queueSqlCommand("select 1 / 0") },
        Refusal("command timeout behind the append (57014)", Duration.ofMillis(400)) { _, s, one, _ -> s.events.append(one, pick(), pick()); s.queueSqlCommand("select pg_sleep(5)") },
        Refusal("backend ended behind the append (57P01)") { _, s, one, _ -> s.events.append(one, pick(), pick()); s.queueSqlCommand("select pg_terminate_backend(pg_backend_pid())") },
        Refusal("deadlock victim once, then saved (40P01)") { b, s, one, _ -> s.events.append(one, pick(), pick()); s.queueOperation(b.refuses(1)) },
        Refusal("deadlock victim four times, given up (40P01)") { b, s, one, _ -> s.events.append(one, pick(), pick()); s.queueOperation(b.refuses(9)) },
        Refusal("refused by the client after every answer") { _, s, one, _ -> s.events.append(one, pick(), pick()); s.queueOperation(RefusesItsAnswer) },
    )

    @Test
    fun which_failed_saves_leave_a_gap() {
        val lines = Collections.synchronizedMap(TreeMap<Int, String>())
        val modes = listOf(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, EventAppendMode.QUICK)
        // a schema per mode and way, side by side
        inParallel(modes.size * Way.entries.size) { lane ->
            val mode = modes[lane / Way.entries.size]
            val way = Way.entries[lane % Way.entries.size]
            Bench("spike_sequences_$lane", pool).use { bench ->
                refusals.forEachIndexed { i, refusal -> lines[(lane / Way.entries.size) * 1000 + i * 10 + way.ordinal] = cell(bench, mode, way, refusal) }
            }
        }
        Results.line("54-refusals", "| Failed save | Append mode | Way | Attempts that failed | Drawn and rolled back | Known, by attempt | Tombstones | Gap | Observer told |")
        Results.line("54-refusals", "|---|---|---|---|---|---|---|---|---|")
        lines.values.forEach { Results.line("54-refusals", it) }
    }

    private fun cell(bench: Bench, mode: EventAppendMode, way: Way, refusal: Refusal): String {
        val rows = bench.rows
        val store = bench.fresh(mode, timeout = refusal.timeout)
        val one = bench.stored()
        val two = bench.stored()
        val before = rows.lastValue()
        assertEquals(emptyList<Long>(), rows.gaps())
        val study = bench.study(way)
        var saved = false
        study.session().use { s ->
            refusal.save(bench, s, one, two)
            try { s.saveChanges(); saved = true } catch (_: Exception) {}
        }
        assertTrue(store.tombstones.awaitPending())
        val live = rows.live()
        val drawn = ((before + 1)..rows.lastValue()).filterNot(live::contains)
        val known = study.failedAttempts.map { it.known }
        // nobody else saves here, so every known number was drawn by this save and rolled back
        assertTrue(drawn.containsAll(known.flatten())) { "$known of $drawn" }
        assertTrue(drawn.containsAll(rows.tombstones()))
        // a connection that dies may take answers with it: SequenceSafetyTests counts how often
        if ((way == Way.HANDLER || way == Way.HANDLER_WHEN_BEHIND) && !refusal.name.startsWith("backend ended")) assertEquals(drawn, known.flatten().sorted(), "${refusal.name}: the handler knows every number")
        return "| ${refusal.name} | ${mode.name} | $way | ${known.size}${if (saved) ", then saved" else ""} | ${drawn.size} | ${known.map { it.size }} | ${rows.tombstones().size} | ${rows.gaps().size} | ${bench.told.toList()} |"
    }
}

internal fun <T> inParallel(count: Int, body: (Int) -> T): List<T> = Executors.newVirtualThreadPerTaskExecutor().use { threads ->
    (0 until count).map { i -> threads.submit(Callable { body(i) }) }.map { it.get(180, TimeUnit.SECONDS) }
}
