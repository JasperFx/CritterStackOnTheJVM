package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventQuery
import net.jasperfx.events.EventStream
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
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
 * Sessions of several tenants over one stream id, on both runtimes (#49). A script is a list of calls: appends of
 * every kind, reads, aggregations, fetches for writing and saves, each by the session's own tenant or by a session
 * nested in it with `forTenant`. The console runs it through Marten's calls and this class through the JVM's, and
 * every call is compared by what it returned, by the exception's kind and by its cost, and then the rows are: the
 * streams', the events' and the snapshots', with their tenants.
 *
 * The scripts run on a store with conjoined events and a multi-tenanted snapshot, under both append modes, and on a
 * store with single tenancy, where a tenant is written and names nothing; each for Guid stream ids and string keys.
 * Marten writes the streams a script reads in one run and the JVM in another, on the same tables.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TenantScriptInteropTests {
    private companion object {
        const val FETCHED_TWICE = "fetched for writing by both in one session"

        /** The call of that script that asks the second tenant for the latest aggregate after the save. */
        const val FETCHED_TWICE_LATEST = 27

        const val RED = "red"
        const val BLUE = "blue"

        /** A tenant id that would end a literal. */
        const val QUOTED = "o'k"
    }

    /** One call: [tenant] is the tenant it is nested for, or null for the session's own; for "session" and "other" the new session's. */
    private data class Call(val name: String, val tenant: String?, val events: List<Any>, val expected: Int?, val named: String?) {
        val json: String get() = DotnetHarness.json.writeValueAsString(buildMap {
            put("call", name)
            if (tenant != null) put(if (name == "other") "as" else "tenant", tenant)
            if (expected != null) put("expected", expected)
            if (named != null) put("named", named)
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

    /** [cost] is Marten's commands or the JVM's round trips, a save's commit counted; null for a call that failed. */
    private data class Answer(val call: String, val result: List<String?>, val error: String?, val cost: Int?)

    private class Script(val name: String, val calls: List<Call>) {
        /** Whether one tenant's stream stays locked while another's is appended to: with single tenancy they are one stream, and the append would wait for itself. */
        val locks: Boolean get() = calls.any { it.name == "other" } && calls.any { it.name.endsWith("-exclusive") }
    }

    private fun call(name: String, tenant: String? = null, vararg events: Any, expected: Int? = null, named: String? = null) =
        Call(name, tenant, events.toList(), expected, named)

    private fun started(rider: String) = TripStarted(rider, 1)
    private val leg = TripLeg(7)
    private val save = call("save")

    /** Everything a tenant can be told of the stream. */
    private fun reads(vararg tenants: String?): List<Call> = tenants.flatMap { tenant ->
        listOf("stream", "state", "query", "aggregate", "last-known", "load", "latest", "latest-log", "project").map { call(it, tenant) }
    }

    /** One stream id under two tenants, each started by a session of its own. */
    private val seeded = listOf(
        call("session", RED), call("start", null, started("ann"), TripLeg(5)), save,
        call("session", BLUE), call("start", null, started("bea")), save, call("session"),
    )

    private fun script(name: String, vararg calls: Any) = Script(name, calls.flatMap { part ->
        @Suppress("UNCHECKED_CAST")
        if (part is Call) listOf(part) else part as List<Call>
    })

    private val scripts = listOf(
        script("started by two tenants in one save", call("start", RED, started("ann"), leg), call("start", BLUE, started("bea")), save, reads(RED, BLUE, QUOTED, null)),
        script("appended by two tenants in one save", call("append", RED, started("ann")), call("append", BLUE, started("bea"), leg), save, reads(RED, BLUE)),
        script("read by sessions of each tenant", seeded, call("session", RED), reads(null), call("session", BLUE), reads(null), call("session", QUOTED), reads(null), call("session"), reads(null)),
        script("a tenant's id in quotes", call("session", QUOTED), call("start", null, started("cal"), leg), save, call("append", null, leg), save, reads(null, RED)),
        script("the default tenant's stream", call("start", null, started("dot"), leg), save, reads(null, RED), call("append", RED, started("ann")), save, call("session"), reads(null, RED)),
        script("appended by one tenant", seeded, call("append", RED, leg, leg), save, reads(RED, BLUE)),
        script("appended by both in one save", seeded, call("append", RED, leg), call("append", BLUE, leg, leg), call("append", RED, leg), save, reads(RED, BLUE)),
        script("started again by its own tenant", seeded, call("start", RED, started("eve")), save, call("session"), reads(RED, BLUE)),
        script("started by a third tenant", seeded, call("start", QUOTED, started("eve")), save, reads(RED, BLUE, QUOTED)),
        script("one of two starts refused", seeded, call("start", QUOTED, started("eve")), call("start", RED, started("eve")), save, call("session"), reads(QUOTED, RED)),
        script("at the version each tenant's stream has", seeded, call("append-expected", RED, leg, expected = 3), call("append-expected", BLUE, leg, expected = 2), save, reads(RED, BLUE)),
        script("at the version another tenant's stream has", seeded, call("append-expected", BLUE, leg, expected = 3), save, call("session"), reads(BLUE)),
        script("optimistically", seeded, call("append-optimistic", RED, leg), call("append-optimistic", BLUE, leg), save, call("append-optimistic", QUOTED, leg), reads(RED, BLUE)),
        script("optimistically, moved on by another tenant", seeded, call("append-optimistic", RED, leg), call("other", BLUE, leg), save, reads(RED, BLUE)),
        script("optimistically, moved on by its own tenant", seeded, call("append-optimistic", RED, leg), call("other", RED, leg), save, call("session"), reads(RED, BLUE)),
        script("exclusively, beside another tenant's append", seeded, call("session", RED), call("append-exclusive", null, leg), call("other", BLUE, leg), save, reads(null, BLUE)),
        script("exclusively, for a tenant with no stream", seeded, call("session", QUOTED), call("append-exclusive", null, leg)),
        script(FETCHED_TWICE, seeded, call("fetch", RED), call("handle", null, leg), call("fetch", BLUE), call("handle", null, leg, leg), save, reads(RED, BLUE)),
        script("a live aggregate written by both in one session", seeded, call("fetch-log", RED, leg), call("fetch-log", BLUE, leg), save, call("latest-log", RED), call("latest-log", BLUE), reads(RED)),
        script("fetched for writing, moved on by another tenant", seeded, call("fetch", RED), call("handle", null, leg), call("other", BLUE, leg), save, reads(RED, BLUE)),
        script("fetched for writing, moved on by its own tenant", seeded, call("fetch", RED), call("handle", null, leg), call("other", RED, leg), save, call("session"), reads(RED, BLUE)),
        script("fetched at another tenant's version", seeded, call("fetch", BLUE, expected = 2), call("fetch", BLUE, expected = 1), call("handle", null, leg), save, reads(BLUE)),
        script("fetched exclusively beside another tenant's append", seeded, call("session", RED), call("fetch-exclusive"), call("handle", null, leg), call("other", BLUE, leg), save, reads(null, BLUE)),
        script("fetched by a tenant with no stream", seeded, call("fetch", QUOTED), call("handle", null, started("eve")), save, reads(QUOTED, RED)),
        script("written by both", seeded, call("write", RED, leg), call("write", BLUE, leg), reads(RED, BLUE)),
        script("consistency enforced, moved on by another tenant", seeded, call("fetch", RED), call("always"), call("other", BLUE, leg), save),
        script("consistency enforced, moved on by its own tenant", seeded, call("fetch", RED), call("always"), call("other", RED, leg), save),
        script("projected for the commit of a nested tenant", call("session", RED), call("start", BLUE, started("bea"), leg), call("project-for-commit", BLUE), call("project-for-commit"), save, reads(BLUE, null)),
        script("projected before the save of a nested tenant", seeded, call("append", RED, leg), call("project", RED), call("project", BLUE), call("project"), save, reads(RED, BLUE)),
        script("ended by one tenant", seeded, call("append", RED, TripEnded(true)), save, reads(RED, BLUE)),
        script("nested for the session's own tenant", call("session", RED), call("start", RED, started("ann")), call("append", null, leg), save, call("append", RED, leg), save, reads(null, RED)),
        script("queried for a named tenant", seeded, call("query", null, named = RED), call("query", RED, named = BLUE), call("query", RED, named = QUOTED)),
        script("ejected", seeded, call("append", RED, leg), call("append", null, leg), call("eject"), save, reads(RED)),
        script("a snapshot held by the session of each tenant", seeded, call("load", RED), call("load", BLUE), call("append", RED, leg), call("append", BLUE, leg), save, call("load", RED), call("load", BLUE), call("append", RED, leg), save, reads(RED, BLUE)),
    )

    /** One shape's schema and store. */
    private inner class Side(val shape: String, val keyed: Boolean, val conjoined: Boolean) {
        val schema = InteropShapes.schemaFor(shape, "_tenant_scripts")
        lateinit var store: DocumentStore
        lateinit var ds: HikariDataSource

        fun open() {
            DotnetHarness.run("create-schema", shape, schema)
            store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
            ds = dataSourceIn(schema)
            // the store's first use of its storage checks the schema, on connections of its own
            run(newStream(), listOf(call("start", null, started("warm")), save) + reads(null))
        }

        fun close() {
            if (::store.isInitialized) store.close()
            if (::ds.isInitialized) ds.close()
        }

        fun newStream(): String = if (keyed) "o'k/" + UUID.randomUUID() else UUID.randomUUID().toString()

        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)

        fun run(stream: String, calls: List<Call>): List<Answer> =
            if (keyed) run(stream, null, InteropKeyedTrip::class.java, InteropKeyedTripLog::class.java, calls)
            else run(stream, UUID.fromString(stream), InteropTrip::class.java, InteropTripLog::class.java, calls)

        /** The script through the JVM's calls, as `Program.TenantScript.cs` runs it through Marten's. */
        private fun <T : Any, L : Any> run(stream: String, id: UUID?, trip: Class<T>, log: Class<L>, calls: List<Call>): List<Answer> {
            var session = store.lightweightSession()
            var handle: EventStream<T>? = null
            return calls.map { call ->
                val data = call.events.toTypedArray()
                val expected = call.expected?.toLong()
                val result = ArrayList<String?>()
                var error: String? = null
                fun handled(found: EventStream<T>) {
                    handle = found
                    result.add("current=${found.currentVersion()}, starting=${found.startingVersion()}")
                    result.add(shown(found.aggregate()))
                }
                val roundTrips = WireCounter.roundTripsOf {
                    try {
                        val scope = if (call.tenant == null || call.name in SESSIONS) session else session.forTenant(call.tenant)
                        val events = scope.events
                        when (call.name) {
                            "session" -> {
                                session.close()
                                session = open(call.tenant)
                                handle = null
                            }
                            "start" -> if (id != null) events.startStream(trip, id, *data) else events.startStream(trip, stream, *data)
                            "append" -> if (id != null) events.append(id, *data) else events.append(stream, *data)
                            "append-expected" ->
                                if (id != null) events.appendExpectingVersion(id, expected!!, *data) else events.appendExpectingVersion(stream, expected!!, *data)
                            "append-optimistic" -> if (id != null) events.appendOptimistic(id, *data) else events.appendOptimistic(stream, *data)
                            "append-exclusive" -> if (id != null) events.appendExclusive(id, *data) else events.appendExclusive(stream, *data)
                            "stream" -> (if (id != null) events.fetchStream(id) else events.fetchStream(stream))
                                .mapTo(result) { "tenant=${it.tenantId()}, type=${it.eventTypeName()}, version=${it.version()}" }
                            "state" -> result.add((if (id != null) events.fetchStreamState(id) else events.fetchStreamState(stream))
                                ?.let { "archived=${it.isArchived()}, type=${it.aggregateType()?.simpleName}, version=${it.version()}" })
                            "query" -> {
                                val query = EventQuery.builder().streamId(stream).pageSize(100)
                                call.named?.let(query::tenantId)
                                val found = events.queryEvents(query.build())
                                result.add("total=${found.totalCount()}")
                                found.events().mapTo(result) { "tenant=${it.tenantId()}, type=${it.eventTypeName()}, version=${it.version()}" }
                            }
                            "aggregate" -> result.add(shown(if (id != null) events.aggregateStream(log, id) else events.aggregateStream(log, stream)))
                            "last-known" -> result.add(shown(if (id != null) events.aggregateStreamToLastKnown(log, id) else events.aggregateStreamToLastKnown(log, stream)))
                            "load" -> result.add(shown(load(scope, trip, id, stream)))
                            "fetch" -> handled(
                                if (id != null) if (expected != null) events.fetchForWriting(trip, id, expected) else events.fetchForWriting(trip, id)
                                else if (expected != null) events.fetchForWriting(trip, stream, expected) else events.fetchForWriting(trip, stream),
                            )
                            "fetch-exclusive" -> handled(if (id != null) events.fetchForExclusiveWriting(trip, id) else events.fetchForExclusiveWriting(trip, stream))
                            "fetch-log" -> {
                                val found = if (id != null) events.fetchForWriting(log, id) else events.fetchForWriting(log, stream)
                                result.add("current=${found.currentVersion()}, starting=${found.startingVersion()}")
                                result.add(shown(found.aggregate()))
                                found.appendMany(*data)
                            }
                            "insert-stored" -> open(call.tenant).use { reading -> scope.insert(load(reading, trip, id, stream)!!) }
                            "handle" -> handle!!.appendMany(*data)
                            "always" -> handle!!.alwaysEnforceConsistency(true)
                            "latest" -> result.add(shown(if (id != null) events.fetchLatest(trip, id) else events.fetchLatest(trip, stream)))
                            "latest-log" -> result.add(shown(if (id != null) events.fetchLatest(log, id) else events.fetchLatest(log, stream)))
                            "project" -> result.add(shown(if (id != null) events.projectLatest(log, id) else events.projectLatest(log, stream)))
                            "project-for-commit" ->
                                result.add(shown(if (id != null) events.projectLatestForCommit(trip, id) else events.projectLatestForCommit(trip, stream)))
                            "write" -> {
                                val writing = { found: EventStream<T> -> handled(found); found.appendMany(*data) }
                                if (id != null) events.writeToAggregate(trip, id, writing) else events.writeToAggregate(trip, stream, writing)
                            }
                            "other" -> open(call.tenant).use { other ->
                                if (id != null) other.events.append(id, *data) else other.events.append(stream, *data)
                                other.saveChanges()
                            }
                            "eject" -> session.ejectAllPendingChanges()
                            "save" -> session.saveChanges()
                            else -> error("No call named ${call.name}")
                        }
                    } catch (e: Exception) {
                        error = if (e.javaClass == IllegalStateException::class.java) "InvalidOperationException" else e.javaClass.simpleName
                    }
                }
                if (error != null) store.awaitPendingTombstones()
                Answer(call.name, result, error, roundTrips.takeIf { error == null && call.name !in SESSIONS })
            }.also { session.close() }
        }

        private fun open(tenant: String?) = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)

        private fun <T : Any> load(session: QuerySession, type: Class<T>, id: UUID?, stream: String): T? =
            if (id != null) session.load(type, id) else session.load(type, stream)

        private fun shown(aggregate: Any?): String? = aggregate?.let { fields(DotnetHarness.json.valueToTree(it)) }

        fun single(sql: String): String = ds.connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } } }

        /** The tombstones behind the event [before], each with its tenant and how far behind, and the tenants of the tombstone stream. */
        fun tombstones(before: Long): List<String> = ds.connection.use { c ->
            val out = ArrayList<String>()
            c.prepareStatement("select seq_id - ?, tenant_id, version = seq_id from mt_events where type = 'tombstone' and seq_id > ? order by seq_id").use { s ->
                s.setLong(1, before)
                s.setLong(2, before)
                s.executeQuery().use { rs -> while (rs.next()) out.add("event +${rs.getLong(1)} ${rs.getString(2)} ${rs.getBoolean(3)}") }
            }
            c.prepareStatement("select distinct s.tenant_id from mt_streams s join mt_events e on e.stream_id = s.id where e.type = 'tombstone' order by 1").use { s ->
                s.executeQuery().use { rs -> while (rs.next()) out.add("stream ${rs.getString(1)}") }
            }
            out
        }

        /** What a script leaves in the tables, each row with its tenant, but for ids, times and the runtime's type names. */
        fun rows(stream: String): List<String> = ds.connection.use { c ->
            val out = ArrayList<String>()
            fun read(what: String, columns: Int, sql: String) = c.prepareStatement(sql).use { s ->
                s.setObject(1, bound(stream))
                s.executeQuery().use { rs -> while (rs.next()) out.add(what + (1..columns).joinToString("") { " " + rs.getString(it) }) }
            }
            read("stream", 4, "select tenant_id, version, type, is_archived from mt_streams where id = ? order by tenant_id")
            read("event", 4, "select tenant_id, version, type, data::text from mt_events where stream_id = ? order by tenant_id, seq_id")
            when {
                conjoined && keyed -> read("snapshot", 3, "select tenant_id, mt_version, (data - 'id')::text from mt_doc_interopkeyedtrip where id = ? order by tenant_id")
                conjoined -> read("snapshot", 3, "select tenant_id, mt_version, (data - 'id')::text from mt_doc_interoptrip where id = ? order by tenant_id")
                keyed -> read("snapshot", 2, "select mt_version, (data - 'id')::text from mt_doc_interopkeyedtrip where id = ?")
                else -> read("snapshot", 2, "select mt_version, (data - 'id')::text from mt_doc_interoptrip where id = ?")
            }
            out
        }
    }

    private val SESSIONS = setOf("session", "other")

    /** An object's members in the order of their names, but for its id. */
    private fun fields(node: JsonNode): String {
        val out = TreeMap<String, String>()
        for ((name, value) in node.properties()) if (!name.equals("id", ignoreCase = true)) out[name.lowercase()] = if (value.isNull) "null" else value.asString()
        return out.entries.joinToString { it.key + "=" + it.value }
    }

    private fun answersOf(step: JsonNode): List<Answer> {
        assertTrue(step["ok"].asBoolean(), "Marten's script: $step")
        return step["answers"].items().map { answer ->
            val call = answer["call"].asString()
            val error = answer["error"].takeUnless { it.isNull }?.asString()?.replace("MartenCommandException", "CommandException")
            val commands = answer["commands"].asInt()
            Answer(call, answer["result"].items().map { if (it.isNull) null else fields(it) }, error,
                (if (call in setOf("save", "write") && commands > 0) commands + 1 else commands).takeIf { error == null && call !in SESSIONS })
        }
    }

    private val sides = listOf(false, true).flatMap { keyed ->
        listOf(
            Side(EventOptionShapes.tenants(keyed, quick = false), keyed, conjoined = true),
            Side(EventOptionShapes.tenants(keyed, quick = true), keyed, conjoined = true),
            Side(if (keyed) InteropShapes.EVENT_SLICE_STRING else InteropShapes.EVENT_SLICE, keyed, conjoined = false),
        )
    }

    @BeforeAll
    fun createSchemas() {
        DotnetHarness.assumeAvailable()
        sides.forEach { it.open() }
    }

    @AfterAll
    fun close() = sides.forEach { it.close() }

    @ParameterizedTest(name = "{0}")
    @CsvSource("event-tenants-guid", "event-tenants-string", "event-tenants-quick-guid", "event-tenants-quick-string", "event-slice", "event-slice-string")
    fun sessions_of_several_tenants_answer_the_same_and_leave_the_same_rows_on_both_runtimes(shape: String) {
        val side = sides.single { it.shape == shape }
        val scripts = if (side.conjoined) this.scripts else this.scripts.filterNot { it.locks }
        val theirs = scripts.map { side.newStream() }
        val steps = DotnetHarness.run("event-calls", side.shape, side.schema, """{"steps":[${
            scripts.withIndex().joinToString(",") { (i, script) ->
                """{"op":"tenant-script","stream":${DotnetHarness.json.writeValueAsString(theirs[i])},"calls":[${script.calls.joinToString(",") { it.json }}]}"""
            }
        }]}""")["steps"].items()

        val differences = ArrayList<String>()
        val measured = TreeMap<String, Int>()
        for ((i, script) in scripts.withIndex()) {
            val mine = side.newStream()
            val expected = answersOf(steps[i])
            val actual = side.run(mine, script.calls)
            for ((n, answer) in expected.withIndex()) {
                measured.merge("${answer.call} ${answer.error ?: answer.cost}", 1, Int::plus)
                // never a round trip more than Marten's commands: a query is one here and two there, a save reads the
                // snapshots of its streams in one round trip, and a session keeps what the session of a tenant holds
                val fewer = answer.cost != null && (actual[n].cost ?: Int.MAX_VALUE) <= answer.cost
                if (!side.conjoined && script.name == FETCHED_TWICE && n == FETCHED_TWICE_LATEST) {
                    // one stream here, fetched twice and written by both handles: what the session of the second holds
                    // is the stream before the save on Marten, and the stream on the JVM
                    assertTrue(answer.result.single()!!.endsWith("version=2") && actual[n].result.single()!!.endsWith("version=5"), "Marten $answer, the JVM ${actual[n]}")
                    continue
                }
                if (answer != (if (fewer) actual[n].copy(cost = answer.cost) else actual[n]))
                    differences.add("${script.name}, call ${n + 1} for ${script.calls[n].tenant}:\n  Marten $answer\n  JVM    ${actual[n]}")
            }
            val rowsOfDotnet = side.rows(theirs[i])
            val rowsOfJvm = side.rows(mine)
            if (rowsOfDotnet != rowsOfJvm) differences.add("${script.name}, rows:\n  Marten $rowsOfDotnet\n  JVM    $rowsOfJvm")
        }
        Results.line("tenant-script-interop", "- $shape: ${scripts.size} scripts each way, ${scripts.sumOf { it.calls.size }} calls, " +
            "${differences.size} differences. Marten's calls by cost or error: $measured")
        assertEquals("", differences.joinToString("\n"))
    }

    /**
     * A save that appends for two tenants and fails behind the appends, when the session has read every number: the
     * tombstones either runtime fills them with, and the rows of the tombstone stream.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource("event-tenants-guid", "event-tenants-string", "event-tenants-quick-guid", "event-tenants-quick-string")
    fun the_tombstones_of_a_failed_save_for_two_tenants(shape: String) {
        val side = sides.single { it.shape == shape }
        val failing = seeded + call("session", RED) + call("append", null, TripLeg(1)) + call("append", BLUE, TripLeg(2)) +
            call("insert-stored", BLUE) + save
        fun left(run: () -> Unit): List<String> {
            val before = side.single("select coalesce(max(seq_id), 0) from mt_events")
            run()
            // written in the background: given three seconds to appear
            var found = side.tombstones(before.toLong())
            for (attempt in 1..30) if (found.none { it.startsWith("event") }) { Thread.sleep(100); found = side.tombstones(before.toLong()) }
            return found
        }
        val stream = side.newStream()
        val theirs = left {
            val answers = answersOf(DotnetHarness.run("event-calls", side.shape, side.schema,
                """{"steps":[{"op":"tenant-script","stream":${DotnetHarness.json.writeValueAsString(stream)},"calls":[${failing.joinToString(",") { it.json }}]}]}""")["steps"].items().single())
            assertEquals("DocumentAlreadyExistsException", answers.last().error)
        }
        val ours = left { assertEquals("DocumentAlreadyExistsException", side.run(side.newStream(), failing).last().error) }
        Results.line("tenant-script-interop", "- $shape, tombstones of a failed save for two tenants: Marten $theirs, the JVM $ours")
        assertEquals(theirs, ours)
    }
}
