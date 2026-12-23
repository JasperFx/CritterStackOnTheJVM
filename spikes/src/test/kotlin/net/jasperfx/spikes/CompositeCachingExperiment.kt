package net.jasperfx.spikes

import net.jasperfx.weasel.*

import net.jasperfx.marten.*

import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.util.UUID
import kotlin.random.Random

/**
 * Step 6 (Q6): how badly does the composite-as-cache-key behaviour hurt, and what fixes it?
 *
 * A seeded, skewed mix of units of work (0-5 upserts per document type, 0-2 stream appends, a version-check select)
 * run four ways on one connection:
 *  A. one composite per unit of work, a fresh String each time;
 *  B. one composite per unit of work, shape-cached String (CompositeCache);
 *  C. canonical composite: one `unnest(...)` upsert per document type (arrays, so the text never varies with the count)
 *     plus one append per stream: the shape depends only on the number of streams;
 *  D. split: every statement its own execute (stable texts, one round trip each).
 */
class CompositeCachingExperiment {
    companion object {
        @JvmStatic @BeforeAll fun schema() { SpikeStore.reset(); Toxi.clear(); Db.exec("insert into mt_streams(id, version) values (?, 7) on conflict do nothing", PROBE) }
        @JvmStatic @AfterAll fun clear() = Toxi.clear()
        val PROBE: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000aa")
        const val UNITS = 1500
    }

    /** The version-check select; records whether its bigint came back in binary (8 bytes) or text. */
    class VersionProbe : StorageOperation {
        var binary = 0; var text = 0
        override val returnsRows get() = true
        override fun configureCommand(builder: CommandBuilder) { builder.appendTemplate("select version from mt_streams where id = ?"); builder.bindUuid(PROBE) }
        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            val rs = result.resultSet!!; rs.next(); if (rs.getBytes(1).size == 8 && rs.getLong(1) == 7L) binary++ else text++
        }
    }

    /** `insert ... select from unnest(uuid[], text[]::jsonb[], uuid[])`: one statement for any number of documents. */
    class BulkUpsert(val table: Identifier, val ids: PooledUuidArray, val json: PooledStringArray, val versions: PooledUuidArray) : StorageOperation {
        constructor(table: String, ids: PooledUuidArray, json: PooledStringArray, versions: PooledUuidArray) : this(Identifier.of(table), ids, json, versions)
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("insert into ").appendIdentifier(table).append(" (id, data, mt_version) select u.id, u.data::jsonb, u.v from unnest(")
                .appendParameter(ids).append(", ").appendParameter(json).append(", ").appendParameter(versions)
                .append(") as u(id, data, v) on conflict (id) do update set data = excluded.data, mt_version = excluded.mt_version, mt_last_modified = now()")
        }
        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (result.updateCount != ids.count.toLong()) failures.add(CommandException("bulk upsert affected ${result.updateCount}, expected ${ids.count}", null))
        }
    }

    /** [order] non-null = the operations in session order (u = user, t = target), as Marten keeps them. */
    private data class Shape(val users: Int, val targets: Int, val streams: IntArray, val order: String? = null)

    private var interleaved = false

    private fun workload(): List<Shape> = if (interleaved) interleavedWorkload() else skewedWorkload()

    /** 1-10 document operations in random session order: the text depends on the ORDER, not just the counts. */
    private fun interleavedWorkload(): List<Shape> {
        val r = Random(5603)
        return List(UNITS) {
            val n = 1 + r.nextInt(10)
            val order = buildString { repeat(n) { append(if (r.nextBoolean()) 'u' else 't') } }
            Shape(order.count { it == 'u' }, order.count { it == 't' }, IntArray(r.nextInt(3)) { 1 + r.nextInt(5) }, order)
        }
    }

    private fun skewedWorkload(): List<Shape> {
        val r = Random(5262)
        fun docs() = when (val x = r.nextDouble()) { in 0.0..0.4 -> 0; in 0.4..0.75 -> 1; in 0.75..0.9 -> 2; else -> 3 + (x * 100).toInt() % 3 }
        fun streams() = when (r.nextDouble()) { in 0.0..0.5 -> 0; in 0.5..0.9 -> 1; else -> 2 }
        return List(UNITS) { val s = streams(); Shape(docs(), docs(), IntArray(s) { 1 + r.nextInt(5) }) }
            .map { if (it.users + it.targets + it.streams.size == 0) it.copy(users = 1) else it }
    }

    private fun build(variant: Char, shape: Shape, uow: UnitOfWork, probe: VersionProbe) {
        if (variant == 'C') {
            val r = uow.rentals
            for (table in listOf("mt_doc_user" to shape.users, "mt_doc_target" to shape.targets)) {
                val n = table.second
                val ids = r.rentUuids(n); val js = r.rentStrings(n); val vs = r.rentUuids(n)
                for (i in 0 until n) { ids[i] = UUID.randomUUID(); js[i] = Fixtures.json(i); vs[i] = UUID.randomUUID() }
                uow.add(BulkUpsert(table.first, ids, js, vs))
            }
        } else if (shape.order != null) {
            for ((i, k) in shape.order.withIndex()) uow.add(UpsertDocument(if (k == 'u') SpikeStore.USER else SpikeStore.TARGET, UUID.randomUUID(), Fixtures.json(i), UUID.randomUUID()))
        } else {
            repeat(shape.users) { uow.add(UpsertDocument(SpikeStore.USER, UUID.randomUUID(), Fixtures.json(it), UUID.randomUUID())) }
            repeat(shape.targets) { uow.add(UpsertDocument(SpikeStore.TARGET, UUID.randomUUID(), Fixtures.json(it), UUID.randomUUID())) }
        }
        for (events in shape.streams) uow.add(Fixtures.quickAppend(uow, UUID.randomUUID(), events, null))
        uow.add(probe)
    }

    private class Stats(var shapes: Int = 0, var statements: Long = 0, var syncs: Int = 0, var parses: Int = 0,
                        var namedParses: Int = 0, var namedBinds: Int = 0, var binds: Int = 0, var binary: Int = 0, var text: Int = 0, var ms: Double = 0.0)

    private fun run(variant: Char, conn: Connection, count: Boolean, cache: CompositeCache?): Stats {
        val exec = BatchExecutor(Db.dataSource())
        val probe = VersionProbe()
        val texts = HashSet<String>()
        val st = Stats()
        val w = if (count) WireCounter() else null
        val t0 = System.nanoTime()
        for (shape in workload()) {
            val uow = UnitOfWork(cache = cache)
            build(variant, shape, uow, probe)
            uow.build()
            if (variant == 'D') {
                // Every statement alone: a one-operation page each, so the text is the operation's own and stable.
                for (op in uow.operations) {
                    val single = UnitOfWork().add(op); single.build()
                    texts.add(single.pages[0].sql); st.statements++
                    exec.executePage(conn, single.pages[0], single.failures)
                }
            } else {
                val page = uow.pages[0]
                texts.add(page.sql); st.statements += page.statementCount
                exec.executePage(conn, page, uow.failures)
                assertTrue(uow.failures.isEmpty(), uow.failures.toString())
            }
            conn.rollback()
            uow.reset()
        }
        st.ms = (System.nanoTime() - t0) / 1e6 / UNITS
        if (w != null) {
            st.syncs = w.syncs.get(); st.parses = w.parses.get(); st.namedParses = w.namedParses.get()
            st.binds = w.lines.count { it.startsWith("FE=> Bind") }
            st.namedBinds = w.lines.count { it.startsWith("FE=> Bind(stmt=S_") }
            w.close()
        }
        st.shapes = texts.size; st.binary = probe.binary; st.text = probe.text
        return st
    }

    @Test @Tag("disruptive") // adds Toxiproxy toxics, shared across lanes
    fun q6_composite_cache_key_behaviour() {
        for (w in listOf(false, true)) { interleaved = w; runWorkload() }
    }

    private fun runWorkload() {
        val names = mapOf('A' to "A. composite per UoW, fresh String", 'B' to "B. composite per UoW, shape-cached String",
            'C' to "C. canonical composite (unnest per document type)", 'D' to "D. split: one execute per statement")
        Results.line("q6", if (!interleaved) "\n**Workload 1, grouped by type:** $UNITS units of work, seeded skewed mix (0-5 upserts per document type, 0-2 stream appends of 1-5 events, one version-check select). pgJDBC defaults: prepareThreshold=5, preparedStatementCacheQueries=256. Syncs include the rollback.\n"
            else "\n**Workload 2, session order:** $UNITS units of work, 1-10 upserts across the two document types in random order (Marten keeps session order), 0-2 appends, one version-check select.\n")
        Results.line("q6", "| variant | distinct SQL texts | statements | Syncs / UoW | Parse / statement | statements bound to a server-prepared (named) statement | version-check result in binary | ms / UoW local | ms / UoW at 1 ms latency |")
        Results.line("q6", "|---|---|---|---|---|---|---|---|---|")
        val stats = HashMap<Char, Stats>()
        for (v in listOf('A', 'B', 'C', 'D')) {
            val cache = if (v == 'B' || v == 'C') CompositeCache(capacity = 4096) else null
            val counted = Db.connect().use { c -> c.autoCommit = false; run(v, c, count = true, cache = cache) }
            val local = Db.connect().use { c -> c.autoCommit = false; run(v, c, count = false, cache = cache) }
            val remote = Db.connect(proxied = true).use { c -> c.autoCommit = false; Toxi.latency(1); try { run(v, c, count = false, cache = cache) } finally { Toxi.clear() } }
            stats[v] = counted
            val pct = { a: Int, b: Number -> "%.0f%%".format(100.0 * a / b.toDouble()) }
            Results.line("q6", "| ${names[v]} | ${counted.shapes} | ${counted.statements} | ${"%.2f".format(counted.syncs.toDouble() / UNITS)} | ${"%.2f".format(counted.parses.toDouble() / counted.statements)} | ${pct(counted.namedBinds, counted.binds)} | ${pct(counted.binary, counted.binary + counted.text)} | ${"%.2f".format(local.ms)} | ${"%.2f".format(remote.ms)} |")
        }
        // The pass condition: canonicalisation reaches prepareThreshold and binary results for repeating shapes.
        val c = stats['C']!!
        assertTrue(c.shapes <= 3, "canonical shapes: ${c.shapes}")
        if (interleaved) assertTrue(stats['A']!!.shapes > 256, "the interleaved workload should overflow pgJDBC's 256-entry cache")
        assertTrue(c.namedBinds.toDouble() / c.binds > 0.95)
        assertTrue(c.binary.toDouble() / (c.binary + c.text) > 0.95)
    }
}
