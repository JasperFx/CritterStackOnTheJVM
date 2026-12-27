package net.jasperfx.spikes.sequences

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.postgresql.jdbc.PgConnection
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * #54: is a number read before a failure always the failed save's own, and does the handler keep what
 * `PreparedStatement.execute()` gives? Counts and equalities only; no test here measures a time.
 */
class SequenceSafetyTests {
    private val pool: HikariDataSource = Db.dataSource(maxPool = 40)

    @AfterEach
    fun close() = pool.close()

    private fun pick(n: Int = 1) = ItemPicked("x", n)
    private val quick = EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS

    private fun DocumentSession.trySave(): Exception? = try { saveChanges(); null } catch (e: Exception) { e }

    // ---- a lost boundary, and how often a contended application leaves a gap today ----

    private class Contention(val saves: Int, val refused: Map<String, Int>, val gaps: Int, val tombstones: Int, val drawn: Long)

    private fun contend(bench: Bench, way: Way, savers: Int, rounds: Int, save: (DocumentSession, Int) -> Unit): Contention {
        val study = bench.study(way)
        val refused = ConcurrentHashMap<String, AtomicInteger>()
        val before = bench.rows.lastValue()
        inParallel(savers) { saver ->
            repeat(rounds) {
                study.session().use { s ->
                    save(s, saver)
                    s.trySave()?.let { e -> refused.computeIfAbsent(e.javaClass.simpleName) { AtomicInteger() }.incrementAndGet() }
                }
            }
        }
        assertTrue(bench.store.tombstones.awaitPending())
        return Contention(savers * rounds, TreeMap(refused.mapValues { it.value.get() }), bench.rows.gaps().size, bench.rows.tombstones().size, bench.rows.lastValue() - before)
    }

    @Test
    fun how_often_contended_saves_leave_a_gap() {
        Results.line("54-contention", "| Saves | Way | Saves made | Refused | Numbers drawn | Tombstones | Gap |")
        Results.line("54-contention", "|---|---|---|---|---|---|---|")
        val ways = listOf(Way.TODAY, Way.HANDLER_WHEN_BEHIND)
        val lines = inParallel(ways.size) { w ->
            val way = ways[w]
            Bench("spike_contention_$w", pool).use { bench ->
                val out = ArrayList<String>()
                fun report(name: String, c: Contention) {
                    out.add("| $name | $way | ${c.saves} | ${c.refused} | ${c.drawn} | ${c.tombstones} | ${c.gaps} |")
                    if (way != Way.TODAY) assertEquals(0, c.gaps, name)
                }
                bench.fresh(quick, tagged = true)
                val seat = SeatTag(UUID.randomUUID())
                report("decisions over one tag, a stream each", contend(bench, way, 12, 25) { s, _ ->
                    val boundary = s.events.fetchForWritingByTags(SeatCount::class.java, StudyModel.seat(seat))
                    boundary.appendOne(s.events.buildEvent(pick()).also { it.withTags(listOf(seat)) })
                })

                bench.fresh(quick)
                val one = bench.stored()
                report("one stream, fetched for writing", contend(bench, way, 12, 25) { s, _ ->
                    s.events.fetchForWriting(EveryPick::class.java, one).appendOne(pick())
                })

                bench.fresh(quick)
                val streams = List(6) { bench.stored() }
                report("two of six streams, each at the version read", contend(bench, way, 12, 25) { s, saver ->
                    val first = streams[(saver + kotlin.random.Random.nextInt(6)) % 6]
                    val second = streams[(streams.indexOf(first) + 1) % 6]
                    s.events.appendOptimistic(first, pick())
                    s.events.appendOptimistic(second, pick())
                })
                out
            }
        }
        lines.flatten().forEach { Results.line("54-contention", it) }
    }

    // ---- whose number is it ----

    /**
     * Savers of two stores (two processes, for all the server knows) on one schema, some saves refused, some replayed.
     * No number an attempt is told may ever be a committed event's, or known to two attempts, and every number
     * drawn is a live event or known to exactly the attempt that lost it.
     */
    @Test
    fun a_number_read_before_the_failure_is_the_failed_attempts_own() {
        Bench("spike_whose", pool).use { bench ->
            bench.fresh(quick)
            bench.open(quick).use { second ->
                val studies = listOf(bench.study(Way.HANDLER), SequenceStudy(second, pool, Way.HANDLER))
                val streams = List(8) { bench.stored() }
                val saved = AtomicInteger()
                inParallel(24) { saver ->
                    val study = studies[saver % 2]
                    repeat(25) { round ->
                        study.session().use { s ->
                            s.events.append(streams[(saver + round) % 8], pick(), pick())
                            s.events.startStream(UUID.randomUUID(), pick())
                            when (round % 5) {
                                0 -> s.store(Parcel(title = "taken"))
                                1 -> s.queueOperation(bench.refuses(60)) // the first calls of the run are deadlock victims: replayed
                                2 -> s.queueSqlCommand("select 1 / 0")
                            }
                            if (s.trySave() == null) saved.incrementAndGet()
                        }
                    }
                }
                studies.forEach { it.toString() }
                assertTrue(bench.store.tombstones.awaitPending())
                assertTrue(second.tombstones.awaitPending())
                val known = studies.flatMap { it.failedAttempts }.flatMap { it.known }
                val live = bench.rows.live().toHashSet()
                val tombstones = bench.rows.tombstones()
                assertEquals(known.size, known.toSet().size, "no number is known to two attempts")
                assertTrue(known.none(live::contains), "no known number is a live event's")
                assertTrue(tombstones.none(live::contains))
                assertEquals((1..bench.rows.lastValue()).toSet(), live + known, "every number is a live event's or known to the attempt that lost it")
                val replayed = studies.flatMap { it.failedAttempts }.count { (it.failure as? CommandException)?.message?.contains("refused") == true }
                assertTrue(replayed > 0)
                Results.line("54-safety", "whose number: 600 saves by 24 savers of two stores: ${saved.get()} saved, ${studies.sumOf { it.failedAttempts.size }} attempts failed ($replayed replayed), ${known.size} numbers known to them, 0 of them a live event's, 0 known twice, 0 unknown; ${tombstones.size} tombstones, ${bench.rows.gaps().size} left by attempts a replay replaced")
            }
        }
    }

    /** A commit that reached the server although the client saw it fail: the events are stored, and no tombstone takes their place. */
    @Test
    fun an_unknown_commit_outcome_leaves_the_events_alone() {
        for (late in listOf(false, true)) Bench("spike_unknown_commit", pool).use { bench ->
            bench.fresh(quick)
            val one = bench.stored()
            val failing = CommitsAndFails(pool, late)
            val study = SequenceStudy(bench.store, failing, Way.HANDLER)
            study.session().use { s ->
                s.events.append(one, pick(), pick())
                assertTrue(s.trySave() != null)
            }
            assertTrue(bench.store.tombstones.awaitPending())
            failing.await()
            assertEquals(5, bench.rows.live().size, "the events are stored")
            assertEquals(0, bench.rows.tombstones().size)
            assertEquals(0, bench.rows.gaps().size)
            Results.line("54-safety", "unknown commit outcome (${if (late) "the commit ends after the tombstone write began" else "the commit ended first"}): 2 events stored, 0 tombstones")
        }
    }

    /** Commits, and tells the client that the connection was lost. */
    private class CommitsAndFails(private val inner: DataSource, private val late: Boolean) : DataSource by inner {
        private val threads = ConcurrentLinkedQueue<Thread>()
        fun await() = threads.forEach(Thread::join)

        override fun getConnection(): Connection = proxy(inner.connection) { method, call, target ->
            when {
                method == "commit" && late -> {
                    threads.add(Thread.startVirtualThread { Thread.sleep(400); target.commit(); target.close() })
                    throw SQLException("the connection was lost", "08006")
                }
                method == "commit" -> { target.commit(); throw SQLException("the connection was lost", "08006") }
                // the transaction is the server's to end now
                late && threads.isNotEmpty() && (method == "rollback" || method == "close") -> null
                else -> call()
            }
        }
    }

    // ---- a connection that dies ----

    @Test
    fun how_often_a_dying_connection_keeps_its_answers() {
        val counts = inParallel(4) { lane ->
            Bench("spike_dying_$lane", pool).use { bench ->
                bench.fresh(quick)
                val one = bench.stored()
                val study = bench.study(Way.HANDLER)
                repeat(12) { study.session().use { s -> s.events.append(one, pick(), pick()); s.queueSqlCommand("select pg_terminate_backend(pg_backend_pid())"); s.trySave() } }
                study.failedAttempts.groupingBy { "${sqlStateOf(it.failure)}, ${it.known.size} of 2 known" }.eachCount()
            }
        }
        val all = TreeMap<String, Int>()
        counts.forEach { it.forEach { (k, v) -> all.merge(k, v, Int::plus) } }
        Results.line("54-safety", "backend ended behind the append: $all")
    }

    private fun sqlStateOf(e: Throwable): String? = generateSequence(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState

    // ---- wrapped connections ----

    @Test
    fun wrapped_connections() {
        val opaque = object : DataSource by pool {
            override fun getConnection(): Connection = proxy(pool.connection) { method, call, _ ->
                when (method) { "isWrapperFor" -> false; "unwrap" -> throw SQLException("not a wrapper"); else -> call() }
            }
        }
        val sources = listOf(
            "HikariCP" to pool,
            "Spring TransactionAwareDataSourceProxy over HikariCP" to TransactionAwareDataSourceProxy(pool),
            "Spring LazyConnectionDataSourceProxy over HikariCP" to LazyConnectionDataSourceProxy(pool),
            "a proxy that does not unwrap" to opaque,
        )
        inParallel(sources.size) { i ->
            val (name, source) = sources[i]
            Bench("spike_wrapped_$i", pool).use { bench ->
                bench.fresh(quick)
                val one = bench.stored()
                val study = SequenceStudy(bench.store, source, Way.HANDLER)
                study.session().use { s -> s.events.append(one, pick()); s.saveChanges() }
                study.session().use { s -> s.events.append(one, pick(), pick()); s.queueSqlCommand("select 1 / 0"); s.trySave() }
                assertTrue(bench.store.tombstones.awaitPending())
                assertEquals(4, bench.rows.live().size, "the good save is stored and the refused one is not")
                val handled = study.handler.handled.get()
                assertEquals(if (source === opaque) 0 else 2, handled, name)
                assertEquals(if (source === opaque) 2 else 0, bench.rows.gaps().size, name)
                Results.line("54-safety", "$name: ${if (handled > 0) "unwraps, no gap" else "does not unwrap: today's path, the gap and the observer's call (${bench.told.toList()})"}")
            }
        }
    }

    /** HikariCP rolls back a connection returned with work uncommitted, and evicts a broken one: both must still happen. */
    @Test
    fun hikari_still_cleans_up_behind_an_unwrapped_connection() {
        Db.dataSource(maxPool = 1).use { single ->
            Bench("spike_hikari", pool).use { bench ->
                bench.fresh(quick)
                val one = bench.stored()
                val study = SequenceStudy(bench.store, single, Way.HANDLER)
                val pid = { single.connection.use { c -> c.unwrap(PgConnection::class.java).backendPID } }
                val first = pid()
                study.session().use { s -> s.events.append(one, pick()); s.queueSqlCommand("select 1 / 0"); s.trySave() }
                assertEquals(first, pid(), "a refused save keeps the connection")
                single.connection.use { c -> assertEquals(org.postgresql.core.TransactionState.IDLE, c.unwrap(PgConnection::class.java).transactionState) }
                study.session().use { s -> s.events.append(one, pick()); s.queueSqlCommand("select pg_terminate_backend(pg_backend_pid())"); s.trySave() }
                val after = pid()
                assertFalse(first == after, "a dead connection is replaced")
                study.session().use { s -> s.events.append(one, pick()); s.saveChanges() }
                Results.line("54-safety", "HikariCP, one connection: kept after a refused statement, idle, and replaced after the backend died")
            }
        }
    }

    // ---- the same bytes, the same round trips ----

    @Test
    fun the_handler_sends_what_the_statement_sends() {
        val shapes = listOf<Pair<String, (DocumentSession, List<UUID>) -> Unit>>(
            "one event" to { s, ids -> s.events.append(ids[0], pick()) },
            "100 events in one stream" to { s, ids -> s.events.append(ids[0], *Array(100) { pick(it) }) },
            "25 streams, one event each" to { s, ids -> ids.take(25).forEach { s.events.append(it, pick()) } },
            "3 events and 2 documents" to { s, ids -> s.events.append(ids[0], pick(), pick(), pick()); s.store(Parcel(ids[1], "a"), Parcel(ids[2], "b")) },
            "3 events with two tags each" to { s, ids ->
                val tags = listOf(SeatTag(ids[3]), BuyerTag(ids[4]))
                s.events.append(ids[0], *Array(3) { i -> s.events.buildEvent(pick(i)).also { it.withTags(tags) } })
            },
            "300 streams, one event each" to { s, ids -> ids.forEach { s.events.append(it, pick()) } },
        )
        Results.line("54-wire", "pgJDBC ${Class.forName("org.postgresql.util.DriverInfo").getField("DRIVER_VERSION").get(null)} at run time")
        Results.line("54-wire", "")
        Results.line("54-wire", "| Save | Way | Round trips | Bind | Execute | Parse, 1st save | Parse, 7th save |")
        Results.line("54-wire", "|---|---|---|---|---|---|---|")
        Bench("spike_wire", pool).use { bench ->
            bench.fresh(quick, tagged = true)
            val ids = List(300) { bench.stored() }
            Db.dataSource(maxPool = 1).use { single ->
                for ((name, shape) in shapes) {
                    val sent = TreeMap<Way, List<String>>()
                    for (way in Way.entries) {
                        single.connection.use { it.unwrap(PgConnection::class.java).queryExecutor.let { q -> assertTrue(q.transactionState.name == "IDLE") } }
                        val study = SequenceStudy(bench.store, single, way, rollbackInsteadOfCommit = true)
                        val counted = (1..7).map {
                            study.session().use { s ->
                                shape(s, ids)
                                WireCounter.forThisThread().use { wire ->
                                    s.saveChanges()
                                    if (it == 7 && way != Way.NOTICE && way != Way.SPLIT) sent[way] = wire.messages().map(::withoutValues)
                                    listOf(wire.roundTrips(), wire.parses(), wire.binds(), wire.executes())
                                }
                            }
                        }
                        val (trips, _, binds, executes) = counted.last()
                        Results.line("54-wire", "| $name | $way | $trips | $binds | $executes | ${counted.first()[1]} | ${counted.last()[1]} |")
                    }
                    assertEquals(sent[Way.TODAY], sent[Way.HANDLER], "$name: the same messages with the same parameter types")
                }
            }
        }
    }

    /** What differs from save to save: the values bound, and the names pgJDBC gives statements and portals. */
    private fun withoutValues(message: String): String =
        message.replace(Regex("<[^<>]*>"), "<>").replace(Regex("\\b[SC]_\\d+\\b"), "S").replace(Regex("S_\\d+"), "S")

    // ---- the timer ----

    /** A cancel already sent when the statement ends must not hit the connection's next statement. */
    @Test
    fun a_late_cancel_hits_no_later_statement() {
        val results = inParallel(8) { lane ->
            Bench("spike_cancel_$lane", pool).use { bench ->
                bench.fresh(quick, timeout = Duration.ofMillis(30))
                val one = bench.stored()
                Db.dataSource(maxPool = 1).use { single ->
                    val study = SequenceStudy(bench.store, single, Way.HANDLER)
                    var cancelled = 0
                    var victims = 0
                    repeat(40) { round ->
                        study.session().use { s ->
                            s.events.append(one, pick())
                            s.queueSqlCommand("select pg_sleep(?)", 0.024 + (round % 8) * 0.001) // ends around the limit
                            val e = s.trySave()
                            if (e != null && sqlStateOf(e) == "57014") cancelled++
                        }
                        single.connection.use { c -> try { c.prepareStatement("select pg_sleep(0.002)").use { it.execute() } } catch (_: SQLException) { victims++ } }
                    }
                    cancelled to victims
                }
            }
        }
        Results.line("54-safety", "timer: 320 saves ending around their limit: ${results.sumOf { it.first }} cancelled, ${results.sumOf { it.second }} later statements hit")
        assertTrue(results.sumOf { it.first } > 0)
        assertEquals(0, results.sumOf { it.second })
    }

    // ---- asking the server afterwards ----

    /**
     * What `currval` and counting find after a refusal behind every append, with other savers at work. Neither may
     * ever name a number that is not the failed save's.
     */
    @Test
    fun what_can_be_found_afterwards() {
        Results.line("54-afterwards", "| Savers beside each other | Refused saves | Their numbers | `currval` found | Counting found, at once | Wrong |")
        Results.line("54-afterwards", "|---|---|---|---|---|---|")
        val lines = inParallel(4) { lane ->
            val savers = listOf(1, 2, 8, 24)[lane]
            Bench("spike_afterwards_$lane", pool).use { bench ->
                bench.fresh(quick)
                val ask = AskAfterwards(bench.schema)
                val streams = List(savers) { bench.stored() }
                val refused = AtomicInteger(); val last = AtomicInteger(); val counted = AtomicInteger(); val wrong = AtomicInteger()
                val claimed = ConcurrentLinkedQueue<Long>()
                val seen = java.util.concurrent.atomic.AtomicLong(bench.rows.lastValue())
                inParallel(savers) { saver ->
                    // the handler tells the truth the other two are checked against; what they find they find without it
                    val study = bench.study(Way.HANDLER)
                    var floor = 0L
                    study.afterRollback = { connection, attempt ->
                        refused.incrementAndGet()
                        val l = ask.currval(connection)!!
                        if (l == attempt.known.last()) last.incrementAndGet() else wrong.incrementAndGet()
                        ask.byCounting(connection, floor, l, 3)?.let { found ->
                            if (found == attempt.known) counted.incrementAndGet() else wrong.incrementAndGet()
                            claimed.addAll(found)
                        }
                    }
                    repeat(40) { round ->
                        study.session().use { s ->
                            val action = s.events.append(streams[saver], pick(), pick(), pick())
                            if (round % 4 == 3) s.queueSqlCommand("select 1 / 0")
                            floor = seen.get() // read before the save is sent
                            if (s.trySave() == null) seen.accumulateAndGet(action.events().last().sequence(), ::maxOf)
                        }
                    }
                }
                val live = bench.rows.live().toHashSet()
                assertTrue(claimed.none(live::contains))
                assertEquals(0, wrong.get())
                "| $savers | ${refused.get()} | ${refused.get() * 3} | ${last.get()} (the last of each save) | ${counted.get() * 3} | ${wrong.get()} |"
            }
        }
        lines.forEach { Results.line("54-afterwards", it) }
    }
}

private fun proxy(target: Connection, answer: (String, () -> Any?, Connection) -> Any?): Connection =
    Proxy.newProxyInstance(SequenceSafetyTests::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
        answer(method.name, {
            try { method.invoke(target, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
        }, target)
    } as Connection
