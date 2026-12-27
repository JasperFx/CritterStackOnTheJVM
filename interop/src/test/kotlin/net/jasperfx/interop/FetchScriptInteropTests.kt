package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventStream
import net.jasperfx.marten.BatchResult
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tools.jackson.databind.JsonNode
import java.util.TreeMap
import java.util.UUID

/**
 * Every fetch of #48 against released .NET Marten, by running the same session on both: a script is a list of calls
 * in one session (`Program.FetchScript.cs` runs it on Marten, [Side.run] here), and each call is compared by what it
 * returned (the handles' versions, the aggregates with their version members, the exception's kind) and by its cost:
 * the commands Marten sent against the round trips the JVM made. The two are equal but for a save, where the JVM never
 * makes more: it reads the snapshots of every inline type in one round trip, and Marten sends a command for each type. Then the rows are compared: the stream's, its
 * events' and its snapshot's.
 *
 * Every script runs four times, on a stream each runtime wrote and by each runtime, for an aggregate kept inline (the
 * trip) and one folded live (the log), with Guid stream ids and with string keys.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FetchScriptInteropTests {
    private companion object {
        const val QUOTED_SUFFIX = "-o'k"
        val NEXT = Call("session")
        val FETCHES = Regex("fetch|batch|many|write")
        const val WRONG_ON_MARTEN = "written; in a batch, saved, moved on and saved"
    }

    /** One call of a script: its name, its events and what else it takes. */
    private data class Call(
        val name: String, val events: List<Any> = emptyList(), val expected: Int? = null, val exclusive: Boolean = false,
        val always: Boolean = false, val handle: Int = 0,
    ) {
        fun json(second: String): String = DotnetHarness.json.writeValueAsString(buildMap {
            put("call", name)
            put("second", second)
            put("handle", handle)
            if (expected != null) put("expected", expected)
            if (exclusive) put("exclusive", true)
            if (always) put("always", true)
            put("events", events.map { e ->
                when (e) {
                    is TripStarted -> mapOf("kind" to "started", "rider" to e.rider, "seats" to e.seats)
                    is TripLeg -> mapOf("kind" to "leg", "km" to e.kilometres)
                    is TripEnded -> mapOf("kind" to "ended", "paid" to e.paid)
                    else -> error("Not a trip event: $e")
                }
            })
        })
    }

    /**
     * What a call answered, on either runtime. [cost] is Marten's commands or the JVM's round trips; a save's commit is
     * a round trip that Marten's session logger is not told of, so it is added there. A call that failed has no cost:
     * its rollback is on one count only.
     */
    private data class Answer(val call: String, val versions: List<Long>?, val aggregates: List<Map<String, String>?>, val error: String?, val cost: Int?)

    private data class Script(val name: String, val seeded: Boolean, val calls: List<Call>)

    private val leg = listOf(TripLeg(7))
    private val fetch = Call("fetch")
    private val append = Call("append", leg)
    private val latest = Call("latest")
    private val project = Call("project")
    private val forCommit = Call("project-for-commit")
    private val save = Call("save")
    private val other = Call("other", listOf(TripLeg(100)))

    private fun script(name: String, vararg calls: Call, seeded: Boolean = true) = Script(name, seeded, calls.toList())

    private val scripts = listOf(
        script("the latest twice", latest, latest),
        script("the latest after the save of a fetch", fetch, append, save, latest, latest),
        script("the latest before the save of a fetch", fetch, append, latest, latest, save, latest),
        script("projected twice before the save", fetch, append, project, project, save, latest),
        script("a plain append projected before and after its save", Call("append-plain", leg), project, save, project, latest),
        script("projected for the commit", fetch, append, forCommit, save, latest),
        script("projected for the commit of an append that names its version", Call("append-expected", leg, expected = 3), forCommit, save, latest),
        script("a plain append is not projected for its commit", Call("append-plain", leg), forCommit, save, latest),
        script("projected for the commit, and then fetched at another version", fetch, append, forCommit, other, fetch, save),
        script("projected for the commit, ejected and fetched again", fetch, append, forCommit, Call("eject"), other, fetch, append, save, latest),
        script("in a batch, saved, moved on and saved", Call("batch"), append, save, Call("forward"), append, save, latest),
        script("in a batch at the stream's version", Call("batch", expected = 2), append, save),
        script("in a batch at another version", Call("batch", expected = 1)),
        script("at another version", Call("fetch", expected = 1), fetch, append, save),
        script("exclusively", Call("fetch", exclusive = true), append, save, latest),
        script("two streams, one of them new", Call("many"), append, Call("append", listOf(TripStarted("bea", 1), TripLeg(3)), handle = 1), save),
        script("two streams, one of them moved on", Call("many"), append, other, save),
        script("written", Call("write", leg), latest, Call("write", leg, exclusive = true), Call("write", leg, expected = 4), latest),
        script("written at another version", Call("write", leg, expected = 1), latest),
        script("nothing appended, consistency enforced", Call("fetch", always = true), save, latest),
        script("nothing appended, consistency enforced, moved on", Call("fetch", always = true), other, save),
        script("nothing appended and moved on", fetch, other, save),
        script("appended and moved on", fetch, append, other, save),
        script("fetched twice", fetch, append, fetch, append, save, latest),
        script("fetched and appended to beside the handle", fetch, append, Call("append-plain", leg), project, save, latest),
        script("ended", fetch, Call("append", listOf(TripEnded(true))), latest, project, save, latest),
        script("a new stream", fetch, Call("append", listOf(TripStarted("cal", 2), TripLeg(1))), latest, project, save, latest,
            Call("forward"), append, save, latest, seeded = false),
        script("a new stream in a batch", Call("batch"), Call("append", listOf(TripStarted("cal", 2))), save, latest, seeded = false),
        script("a started stream", Call("start", listOf(TripStarted("dot", 2), TripLeg(1))), project, forCommit, save, latest, seeded = false),
        script("no stream", latest, project, forCommit, save, seeded = false),
    )

    /**
     * Scripts of several sessions, for the aggregate write cache: a fetch finds in it what an earlier session of the
     * script saved. The entry is current, behind the stream (another process of the store would write past it; here it
     * is "other", which is no fetch and leaves the cache alone), taken by a session that was closed, or refused.
     */
    private val sessions = listOf(
        script("fetched, saved and fetched by the next sessions", fetch, append, save, NEXT, fetch, append, save, NEXT, fetch, append, save),
        script("nothing to save, then the next session", fetch, save, NEXT, fetch, append, save),
        script("moved on between two sessions", fetch, append, save, NEXT, other, fetch, append, save, NEXT, fetch),
        script("closed with nothing saved", fetch, append, NEXT, fetch, append, save, NEXT, fetch),
        script("refused, then the next session", fetch, append, other, save, NEXT, fetch, append, save, NEXT, fetch),
        script("in a batch, over sessions", Call("batch"), append, save, NEXT, Call("batch"), append, save, NEXT, other, Call("batch"), append, save),
        script("several streams, over sessions", Call("many"), append, save, NEXT, Call("many"), append, save, NEXT, other, Call("many")),
        script("exclusively, over sessions", Call("fetch", exclusive = true), append, save, NEXT, Call("fetch", exclusive = true), append, save, NEXT, fetch),
        script("at an expected version, over sessions", fetch, append, save, NEXT, Call("fetch", expected = 3), append, save, NEXT, Call("fetch", expected = 3), fetch),
        script("projected before the save, then the next session", fetch, append, project, latest, save, NEXT, fetch),
        script("projected for the commit, then the next session", fetch, append, forCommit, save, NEXT, fetch),
        script("ended, then the next session", fetch, Call("append", listOf(TripEnded(true))), save, NEXT, fetch, save, NEXT, fetch),
        script("a new stream, then the next sessions", fetch, Call("append", listOf(TripStarted("cal", 2))), save, NEXT, fetch, append, save, NEXT, fetch, seeded = false),
        script("written, over sessions", Call("write", leg), NEXT, Call("write", leg), NEXT, Call("write", leg, exclusive = true), NEXT, latest, fetch),
    )

    private inner class Side(val keyed: Boolean) {
        val shape = if (keyed) InteropShapes.EVENT_SLICE_STRING else InteropShapes.EVENT_SLICE
        val schema = InteropShapes.schemaFor(shape, "_fetch_scripts")
        lateinit var store: DocumentStore

        /** The same store with every aggregate of the scripts in its write cache. */
        lateinit var cached: DocumentStore
        lateinit var ds: HikariDataSource

        fun open() {
            DotnetHarness.run("create-schema", shape, schema)
            store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
            ds = dataSourceIn(schema)
            // the store's first use of its storage checks the schema, on connections of its own
            val warm = newStream()
            seed(warm)
            cached = JvmStoreSchema.storeFor(shape, schema, TestDataSource()) { options ->
                options.events { for (type in listOf("trip", "log")) it.cacheAggregatesForWriting(typeOf(type)) }
            }
            for (each in listOf(store, cached)) {
                seed(newStream(), each)
                each.lightweightSession().use { session -> for (type in listOf("trip", "log")) latest(session, typeOf(type), warm) }
            }
        }

        fun close() {
            if (::store.isInitialized) store.close()
            if (::cached.isInitialized) cached.close()
            if (::ds.isInitialized) ds.close()
        }

        fun newStream(): String = if (keyed) "trip/" + UUID.randomUUID() + QUOTED_SUFFIX else UUID.randomUUID().toString()

        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)

        fun typeOf(aggregate: String): Class<out Any> = when (aggregate) {
            "trip" -> if (keyed) InteropKeyedTrip::class.java else InteropTrip::class.java
            else -> if (keyed) InteropKeyedTripLog::class.java else InteropTripLog::class.java
        }

        fun dotnet(steps: List<String>, cached: Boolean = false): List<JsonNode> =
            DotnetHarness.run("event-calls", shape, schema, """{"cache":$cached,"steps":[${steps.joinToString(",")}]}""")["steps"].items()

        fun seed(stream: String, store: DocumentStore = this.store) = store.lightweightSession().use { session ->
            if (keyed) session.events.startStream(typeOf("trip"), stream, TripStarted("ann", 3), TripLeg(5))
            else session.events.startStream(typeOf("trip"), UUID.fromString(stream), TripStarted("ann", 3), TripLeg(5))
            session.saveChanges()
        }

        private fun <T : Any> latest(session: DocumentSession, type: Class<T>, stream: String): T? =
            if (keyed) session.events.fetchLatest(type, stream) else session.events.fetchLatest(type, UUID.fromString(stream))

        /** The script through the JVM's calls, as `Program.FetchScript.cs` runs it through Marten's. */
        fun <T : Any> run(type: Class<T>, stream: String, second: String, calls: List<Call>, store: DocumentStore = this.store): List<Answer> {
            var session = store.lightweightSession()
            var events = session.events
            val id = if (keyed) null else UUID.fromString(stream)
            var handles: List<EventStream<T>> = emptyList()
            return calls.map { call ->
                val data = call.events.toTypedArray()
                val expected = call.expected?.toLong()
                val aggregates = ArrayList<Map<String, String>?>()
                var versions: List<Long>? = null
                var error: String? = null
                val roundTrips = WireCounter.roundTripsOf {
                    try {
                        when (call.name) {
                            "fetch" -> {
                                val handle = if (id != null) when {
                                    call.exclusive -> events.fetchForExclusiveWriting(type, id)
                                    expected != null -> events.fetchForWriting(type, id, expected)
                                    else -> events.fetchForWriting(type, id)
                                } else when {
                                    call.exclusive -> events.fetchForExclusiveWriting(type, stream)
                                    expected != null -> events.fetchForWriting(type, stream, expected)
                                    else -> events.fetchForWriting(type, stream)
                                }
                                if (call.always) handle.alwaysEnforceConsistency(true)
                                handles = listOf(handle)
                                versions = versionsOf(handles)
                                aggregates.add(shown(handle.aggregate()))
                            }
                            "batch" -> {
                                val batch = session.createBatchQuery()
                                val writing: BatchResult<EventStream<T>> = if (id != null) {
                                    if (expected != null) batch.events.fetchForWriting(type, id, expected) else batch.events.fetchForWriting(type, id)
                                } else if (expected != null) batch.events.fetchForWriting(type, stream, expected) else batch.events.fetchForWriting(type, stream)
                                val latest = if (id != null) batch.events.fetchLatest(type, id) else batch.events.fetchLatest(type, stream)
                                batch.execute()
                                handles = listOf(writing.get())
                                versions = versionsOf(handles)
                                aggregates.add(shown(handles[0].aggregate()))
                                aggregates.add(shown(latest.get()))
                            }
                            "many" -> {
                                handles = events.fetchManyForWriting(type, listOf(bound(stream), bound(second)))
                                versions = versionsOf(handles)
                                handles.mapTo(aggregates) { shown(it.aggregate()) }
                            }
                            "append" -> {
                                handles[call.handle].appendMany(*data)
                                versions = versionsOf(handles)
                            }
                            "append-plain" -> if (id != null) events.append(id, *data) else events.append(stream, *data)
                            "append-expected" ->
                                if (id != null) events.appendExpectingVersion(id, expected!!, *data) else events.appendExpectingVersion(stream, expected!!, *data)
                            "start" -> if (id != null) events.startStream(type, id, *data) else events.startStream(type, stream, *data)
                            "latest" -> aggregates.add(shown(latest(session, type, stream)))
                            "project" -> aggregates.add(shown(if (id != null) events.projectLatest(type, id) else events.projectLatest(type, stream)))
                            "project-for-commit" ->
                                aggregates.add(shown(if (id != null) events.projectLatestForCommit(type, id) else events.projectLatestForCommit(type, stream)))
                            "write" -> {
                                val writing = { handle: EventStream<T> ->
                                    versions = versionsOf(listOf(handle))
                                    aggregates.add(shown(handle.aggregate()))
                                    handle.appendMany(*data)
                                }
                                if (id != null) when {
                                    call.exclusive -> events.writeExclusivelyToAggregate(type, id, writing)
                                    expected != null -> events.writeToAggregate(type, id, expected, writing)
                                    else -> events.writeToAggregate(type, id, writing)
                                } else when {
                                    call.exclusive -> events.writeExclusivelyToAggregate(type, stream, writing)
                                    expected != null -> events.writeToAggregate(type, stream, expected, writing)
                                    else -> events.writeToAggregate(type, stream, writing)
                                }
                            }
                            "forward" -> {
                                handles.forEach { it.tryFastForwardVersion() }
                                versions = versionsOf(handles)
                            }
                            "eject" -> session.ejectAllPendingChanges()
                            "save" -> session.saveChanges()
                            "session" -> {
                                session.close()
                                session = store.lightweightSession()
                                events = session.events
                                handles = emptyList()
                            }
                            "other" -> store.lightweightSession().use { other ->
                                if (id != null) other.events.append(id, *data) else other.events.append(stream, *data)
                                other.saveChanges()
                            }
                            else -> error("No call named ${call.name}")
                        }
                    } catch (e: Exception) {
                        error = if (e is IllegalStateException && e.javaClass == IllegalStateException::class.java) "InvalidOperationException" else e.javaClass.simpleName
                    }
                }
                if (error != null) store.awaitPendingTombstones()
                Answer(call.name, versions, aggregates, error, roundTrips.takeIf { error == null && call.name != "other" })
            }.also { session.close() }
        }

        private fun versionsOf(handles: List<EventStream<*>>): List<Long> = handles.flatMap { listOf(it.startingVersion(), it.currentVersion()) }

        private fun shown(aggregate: Any?): Map<String, String>? = aggregate?.let { fields(DotnetHarness.json.valueToTree(it)) }

        /** What a script leaves in the tables, but for ids, times and the runtime's type names. */
        fun rows(stream: String): List<String> = ds.connection.use { c ->
            val out = ArrayList<String>()
            c.prepareStatement("select version, type, is_archived from mt_streams where id = ?").use { s ->
                s.setObject(1, bound(stream))
                s.executeQuery().use { rs -> while (rs.next()) out.add("stream ${rs.getLong(1)} ${rs.getString(2)} ${rs.getBoolean(3)}") }
            }
            c.prepareStatement("select version, type, data::text from mt_events where stream_id = ? order by seq_id").use { s ->
                s.setObject(1, bound(stream))
                s.executeQuery().use { rs -> while (rs.next()) out.add("event ${rs.getLong(1)} ${rs.getString(2)} ${rs.getString(3)}") }
            }
            val table = if (keyed) "mt_doc_interopkeyedtrip" else "mt_doc_interoptrip"
            c.prepareStatement(
                "select (data - 'id')::text, mt_version from $table where id = ?", // sql-gate: a table name of this class's own
            ).use { s ->
                s.setObject(1, bound(stream))
                s.executeQuery().use { rs -> while (rs.next()) out.add("snapshot ${rs.getString(1)} ${rs.getLong(2)}") }
            }
            out
        }
    }

    private val saves = setOf("save", "write")

    private fun fields(node: JsonNode): Map<String, String> {
        val out = TreeMap<String, String>()
        for ((name, value) in node.properties()) if (!name.equals("id", ignoreCase = true)) out[name.lowercase()] = value.asString()
        return out
    }

    private fun answersOf(step: JsonNode): List<Answer> {
        assertTrue(step["ok"].asBoolean(), "Marten's script: $step")
        return step["answers"].items().map { answer ->
            val call = answer["call"].asString()
            val error = answer["error"].takeUnless { it.isNull }?.asString()
            val commands = answer["commands"].asInt()
            Answer(
                call,
                answer["versions"].takeUnless { it.isNull }?.items()?.map(JsonNode::asLong),
                answer["aggregates"].items().map { if (it.isNull) null else fields(it) },
                error,
                (if (call in saves && commands > 0) commands + 1 else commands).takeIf { error == null && call != "other" },
            )
        }
    }

    private val guid = Side(keyed = false)
    private val string = Side(keyed = true)

    @BeforeAll
    fun createSchemas() {
        DotnetHarness.assumeAvailable()
        guid.open()
        string.open()
    }

    @AfterAll
    fun close() {
        guid.close()
        string.close()
    }

    private fun quoted(text: String): String = DotnetHarness.json.writeValueAsString(text)

    @ParameterizedTest(name = "{0}, string keys: {1}")
    @CsvSource("trip,false", "trip,true", "log,false", "log,true")
    fun a_session_of_fetches_answers_the_same_and_leaves_the_same_rows_on_both_runtimes(aggregate: String, keyed: Boolean) =
        compare(aggregate, keyed, cached = false)

    /**
     * The same scripts and those of several sessions with the aggregate write cache on in both stores: the same
     * answers and rows again, and the JVM's answers are those it gives with no cache. Two differences:
     *  - Where an entry turns out to be of no use Marten's fetch of one stream takes a second command, and the JVM's is
     *    one round trip whatever the cache held.
     *  - Once a save has put an aggregate in the cache the JVM's session has let go of it, so the session's next
     *    `fetchLatest` reads (one round trip). Marten's session goes on with the instance that is in the cache, and in
     *    the live scripts of [WRONG_ON_MARTEN] answers with an aggregate that is not the stream's at the version it names.
     */
    @ParameterizedTest(name = "{0}, string keys: {1}")
    @CsvSource("trip,false", "trip,true", "log,false", "log,true")
    fun sessions_with_the_write_cache_answer_the_same_and_leave_the_same_rows_on_both_runtimes(aggregate: String, keyed: Boolean) =
        compare(aggregate, keyed, cached = true)

    private fun compare(aggregate: String, keyed: Boolean, cached: Boolean) {
        val scripts = if (cached) this.scripts + sessions else this.scripts
        val side = if (keyed) string else guid

        class Run(val script: Script, val seededByDotnet: Boolean) {
            val stream = side.newStream()
            val second = side.newStream()
            val label = "$aggregate, ${if (keyed) "string keys" else "Guid ids"}: ${script.name}, on a stream ${if (seededByDotnet) "Marten" else "the JVM"} wrote"
        }

        val onDotnet = scripts.flatMap { listOf(Run(it, true), Run(it, false)) }
        val onJvm = scripts.flatMap { listOf(Run(it, true), Run(it, false)) }
        val seeds = (onDotnet + onJvm).filter { it.script.seeded }
        seeds.filterNot { it.seededByDotnet }.forEach { side.seed(it.stream) }

        // one console call: the streams Marten starts, and then its runs of every script
        val starts = seeds.filter { it.seededByDotnet }.map {
            """{"op":"start","stream":${quoted(it.stream)},"aggregate":"trip","events":[{"kind":"started","rider":"ann","seats":3},{"kind":"leg","km":5}]}"""
        }
        val steps = side.dotnet(starts + onDotnet.map { run ->
            """{"op":"script","stream":${quoted(run.stream)},"aggregate":"$aggregate","calls":[${run.script.calls.joinToString(",") { it.json(run.second) }}]}"""
        }, cached)
        steps.take(starts.size).forEach { assertTrue(it["ok"].asBoolean(), "Marten's start: $it") }

        val differences = ArrayList<String>()
        val wrongOnMarten = java.util.TreeSet<String>()
        val measured = TreeMap<String, Int>()
        for ((i, theirs) in onDotnet.withIndex()) {
            val mine = onJvm[i]
            val expected = answersOf(steps[starts.size + i])
            val actual = side.run(side.typeOf(aggregate), mine.stream, mine.second, mine.script.calls, if (cached) side.cached else side.store)
            for (call in expected) measured.merge("${call.call} ${call.error ?: call.cost}", 1, Int::plus)
            for ((n, call) in expected.withIndex()) {
                val fewer = call.call in saves || (cached && FETCHES.matches(call.call))
                val saved = fewer && call.cost != null && (actual[n].cost ?: Int.MAX_VALUE) <= call.cost
                val readAgain = cached && call.call == "latest" && call.cost == 0 && actual[n].cost == 1
                if (cached && call.aggregates != actual[n].aggregates && mine.script.name in WRONG_ON_MARTEN.split("; ")) {
                    wrongOnMarten.add(mine.script.name)
                    continue
                }
                if (call != (if (saved || readAgain) actual[n].copy(cost = call.cost) else actual[n])) differences.add("${mine.label}, call ${n + 1}:\n  Marten $call\n  JVM    ${actual[n]}")
            }
            for ((what, a, b) in listOf(Triple("rows", theirs.stream, mine.stream), Triple("second stream's rows", theirs.second, mine.second))) {
                val rowsOfDotnet = side.rows(a)
                val rowsOfJvm = side.rows(b)
                if (rowsOfDotnet != rowsOfJvm) differences.add("${mine.label}, $what:\n  Marten $rowsOfDotnet\n  JVM    $rowsOfJvm")
            }
        }
        if (cached) {
            for (script in scripts) {
                val (one, two) = side.newStream() to side.newStream()
                val (cachedOne, cachedTwo) = side.newStream() to side.newStream()
                if (script.seeded) listOf(one, cachedOne).forEach { side.seed(it) }
                val plain = side.run(side.typeOf(aggregate), one, two, script.calls).map { it.copy(cost = null) }
                val withCache = side.run(side.typeOf(aggregate), cachedOne, cachedTwo, script.calls, side.cached).map { it.copy(cost = null) }
                // with no cache both runtimes answer a live fetchLatest after a handle was moved on and saved again without
                // the first save's events (three of four): the session's held aggregate. With one the JVM reads all four.
                val movedOn = aggregate == "log" && script.name == "in a batch, saved, moved on and saved"
                if (movedOn) assertEquals(listOf("3", "4"), listOf(plain, withCache).map { it.last().aggregates.single()!!["events"] })
                else if (plain != withCache) differences.add("${script.name}, on the JVM:\n  no cache $plain\n  cache    $withCache")
            }
            // both are live aggregates: an inline one is replaced in Marten's session by the one its save projected
            assertEquals(if (aggregate == "log") WRONG_ON_MARTEN.split("; ").toSortedSet() else emptySet<String>(), wrongOnMarten)
        }
        Results.line("fetch-script-interop", "- $aggregate, ${if (keyed) "string keys" else "Guid ids"}${if (cached) ", write cache on" else ""}: ${scripts.size} scripts, ${onJvm.size} runs each way, " +
            "${scripts.sumOf { it.calls.size }} calls, ${differences.size} differences${if (wrongOnMarten.isEmpty()) "" else ", with ${wrongOnMarten.size} scripts Marten answers wrongly set apart"}. Marten's calls by cost or error: $measured")
        assertEquals("", differences.joinToString("\n"))
    }

    /**
     * What Marten 10.7.0 answers when a session goes on after a save that put its live aggregate in the write cache:
     * `WriteToAggregate`, `FetchLatest` and `WriteToAggregate` again. The second handler is given the three events of
     * version 3 counted as four, where the same session with no cache, and the JVM with one, count three.
     */
    @ParameterizedTest(name = "string keys: {0}")
    @CsvSource("false", "true")
    fun a_session_that_goes_on_after_a_cached_save_is_given_a_wrong_aggregate_by_marten(keyed: Boolean) {
        val side = if (keyed) string else guid
        val calls = listOf(Call("write", leg), latest, Call("write", leg))
        fun onMarten(cached: Boolean): List<Answer> {
            val stream = side.newStream().also { side.seed(it) }
            return answersOf(side.dotnet(listOf(
                """{"op":"script","stream":${quoted(stream)},"aggregate":"log","calls":[${calls.joinToString(",") { it.json(stream) }}]}"""), cached).single())
        }
        fun given(answers: List<Answer>) = answers[2].versions to answers[2].aggregates.single()!!.getValue("events")
        val mine = side.newStream().also { side.seed(it) }
        assertEquals(listOf(3L, 3L) to "3", given(onMarten(cached = false)))
        assertEquals(listOf(3L, 3L) to "4", given(onMarten(cached = true)))
        assertEquals(listOf(3L, 3L) to "3", given(side.run(side.typeOf("log"), mine, mine, calls, side.cached)))
    }

    /**
     * Where the two differ, and did before #48: after a refused save Marten's session still holds the event
     * statements it built, and sends them again with the next save's, so a retry on the same session is refused
     * whatever is fetched again. The JVM builds a save's statements from the session's streams each time.
     */
    @ParameterizedTest(name = "{0}, string keys: {1}")
    @CsvSource("trip,false", "log,true")
    fun a_save_refused_and_then_fetched_again_is_saved_by_the_jvm_and_refused_again_by_marten(aggregate: String, keyed: Boolean) {
        val side = if (keyed) string else guid
        val calls = listOf(fetch, append, other, save, fetch, save)
        val theirs = side.newStream()
        val mine = side.newStream()
        side.seed(theirs)
        side.seed(mine)
        val refused = "EventStreamUnexpectedMaxEventIdException"
        val onDotnet = answersOf(side.dotnet(listOf(
            """{"op":"script","stream":${quoted(theirs)},"aggregate":"$aggregate","calls":[${calls.joinToString(",") { it.json(theirs) }}]}""")).single())
        val onJvm = side.run(side.typeOf(aggregate), mine, mine, calls)
        assertEquals(listOf(refused, null, refused), listOf(onDotnet[3].error, onDotnet[4].error, onDotnet[5].error))
        assertEquals(listOf(refused, null, null), listOf(onJvm[3].error, onJvm[4].error, onJvm[5].error))
        assertEquals("stream 3 ", side.rows(theirs)[0].take(9))
        assertEquals("stream 4 ", side.rows(mine)[0].take(9))
    }
}
