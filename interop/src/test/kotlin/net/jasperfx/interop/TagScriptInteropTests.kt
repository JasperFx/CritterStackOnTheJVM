package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.EventTag
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.EventTagQueryCondition
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.events.EventStoreOperations
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tagged events on both runtimes (#51). A script is a list of calls: appends of events tagged by hand, by their
 * members and by a rule, reads by tags, and deletions. The console runs it through Marten's calls
 * (`Program.Tags.cs`) and this class through the JVM's, each with streams and tag values of its own in one schema.
 * Every call is compared by what it returned, by the exception's kind and by its cost, and then the rows are: the tag
 * tables' and the version table's. Last, each runtime makes the script's reads again over what the other wrote.
 *
 * What Marten 10.7.0 does otherwise is asserted by name in the tests at the end, so that a Marten release that changes
 * it fails here.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TagScriptInteropTests {
    private companion object {
        val runs = AtomicInteger()

        const val RED = "red"
        const val BLUE = "blue"

        @JvmStatic
        fun shapes(): List<String> = TagShapes.names
    }

    /** One run's streams and tag values, each written back as its name, so that two runs compare. */
    private class Values(private val keyed: Boolean) {
        private val run = runs.incrementAndGet()
        private val salt = UUID.randomUUID().mostSignificantBits
        private val names = HashMap<String, String>()
        val streams = ArrayList<String>()

        private fun named(type: String, n: Int, value: String): Tag { names["$type:$value"] = "$type $n"; return Tag(type, value) }
        fun student(n: Int) = named("student", n, UUID(salt, n.toLong()).toString())
        fun course(n: Int) = named("course", n, "o'k $salt/$n")
        fun term(n: Int) = named("term", n, (run * 1000 + n).toString())
        fun ledger(n: Int) = named("ledger", n, (run * 10_000_000_000L + n).toString())
        fun room(n: Int) = named("room", n, (run * 20 + n).toString())
        fun day(n: Int) = named("day", n, LocalDate.of(2026, 1, 1).plusDays(run * 20L + n).toString())
        fun stream(n: Int): String {
            while (streams.size <= n) streams.add(if (keyed) "o'k/" + UUID.randomUUID() else UUID.randomUUID().toString())
            return streams[n]
        }

        fun anonymous(text: String): String = names.entries.fold(text) { t, (value, name) -> t.replace(value, name) }
        fun tags(type: String): List<Pair<String, String>> = names.entries.filter { it.key.startsWith("$type:") }.map { it.key.substringAfter(':') to it.value }
    }

    private data class Tag(val type: String, val value: String)
    private data class Where(val tag: Tag, val event: String? = null)
    private data class Event(val kind: String, val who: String, val tags: List<Tag>?, val student: String? = null, val course: String? = null)
    private data class Call(
        val call: String, val session: String = "a", val tenant: String? = null, val stream: String? = null, val events: List<Event>? = null,
        val where: List<Where>? = null, val values: List<Tag>? = null, val tags: Boolean? = null, val of: String? = null,
    ) {
        val reads: Boolean get() = call in setOf("query", "exists", "aggregate", "batch", "events")

        fun json(): Map<String, Any> = buildMap<String, Any> {
            put("call", call)
            put("session", session)
            tenant?.let { put("tenant", it) }
            stream?.let { put("stream", it) }
            events?.let { all ->
                put("events", all.map { e ->
                    buildMap<String, Any> {
                        put("kind", e.kind)
                        put("who", e.who)
                        if (e.tags != null) put("tags", e.tags.map(::tag))
                        e.student?.let { put("student", it) }
                        e.course?.let { put("course", it) }
                    }
                })
            }
            where?.let { all -> put("where", all.map { w -> if (w.event == null) tag(w.tag) else tag(w.tag) + ("event" to w.event) }) }
            this@Call.values?.let { all -> put("values", all.map { t -> tag(t) }) }
            tags?.let { put("tags", it) }
            of?.let { put("of", it) }
        }

        private fun tag(t: Tag): Map<String, String> = mapOf("type" to t.type, "value" to t.value)
    }

    /** [cost] is Marten's commands or the JVM's round trips, a save's commit counted; null for a call that failed. */
    private data class Answer(val call: String, val result: List<String?>, val error: String?, val cost: Int?)

    private fun taken(who: String, vararg tags: Tag) = Event("taken", who, tags.asList())
    private fun dropped(who: String, vararg tags: Tag) = Event("dropped", who, tags.asList())
    private fun moved(who: String, student: Tag, course: Tag, vararg tags: Tag) = Event("moved", who, tags.asList().ifEmpty { null }, student.value, course.value)
    private fun noted(who: String, course: Tag) = Event("noted", who, null, course = course.value)
    private val save = Call("save")
    private fun open(tenant: String?, session: String = "a") = Call("open", session, tenant)
    private fun start(stream: String, vararg events: Event) = Call("start", stream = stream, events = events.asList())
    private fun append(stream: String, vararg events: Event) = Call("append", stream = stream, events = events.asList())

    /** Every read by [where], and the query by the tag values alone. */
    private fun reads(vararg where: Where): List<Call> {
        val all = where.asList()
        return listOf(
            Call("query", where = all), Call("query", where = all, tags = true), Call("exists", where = all), Call("aggregate", where = all),
            Call("batch", where = all), Call("events", where = all), Call("events", where = all, tags = true),
            Call("events", values = all.map { it.tag }, tags = true),
        )
    }

    private fun by(vararg tags: Tag) = tags.map { Where(it) }.toTypedArray()

    private val scripts: List<Pair<String, (Values) -> List<Call>>> = listOf(
        "every kind of tag value" to { v ->
            val tags = arrayOf(v.student(0), v.course(0), v.term(0), v.ledger(0), v.room(0), v.day(0))
            listOf(start(v.stream(0), taken("ann", *tags)), save, append(v.stream(0), dropped("bob", *tags)), save) + tags.flatMap { reads(Where(it)) }
        },
        "several tags of one type" to { v ->
            listOf(start(v.stream(0), taken("ann", v.student(0), v.student(1), v.student(2), v.course(0))), save,
                append(v.stream(0), taken("bob", v.student(1), v.student(3)), dropped("ann", v.student(2))), save) +
                (0..3).flatMap { reads(Where(v.student(it))) } + reads(*by(v.student(0), v.student(3))) + reads(*by(v.student(1), v.student(2)))
        },
        "tagged by members and by a rule" to { v ->
            listOf(append(v.stream(0), moved("ann", v.student(0), v.course(0)), noted("ann", v.course(1))), save) +
                reads(Where(v.student(0))) + reads(Where(v.course(0))) + reads(Where(v.course(1)))
        },
        "events of some types" to { v ->
            listOf(append(v.stream(0), taken("ann", v.course(0)), dropped("ann", v.course(0))), append(v.stream(1), taken("bob", v.course(0))), save) +
                reads(Where(v.course(0), "taken")) + reads(Where(v.course(0), "dropped")) + reads(Where(v.course(0), "moved")) +
                reads(Where(v.course(0), "taken"), Where(v.course(0), "dropped"))
        },
        "two streams in one save" to { v ->
            listOf(start(v.stream(0), taken("ann", v.course(0), v.student(0))), start(v.stream(1), taken("bob", v.course(0), v.student(1))), save,
                append(v.stream(1), dropped("bob", v.course(0), v.student(1))), append(v.stream(0), dropped("ann", v.course(1))), save) +
                reads(Where(v.course(0))) + reads(Where(v.student(1))) + reads(Where(v.course(1)))
        },
        "events with no tag" to { v ->
            listOf(start(v.stream(0), taken("ann"), taken("bob", v.course(0)), dropped("cal")), save, append(v.stream(0), taken("dot")), save) +
                reads(Where(v.course(0))) + reads(Where(v.course(9)))
        },
        "a stream that is deleted" to { v ->
            listOf(start(v.stream(0), taken("ann", v.course(0), v.student(0))), start(v.stream(1), taken("bob", v.course(0), v.day(1), v.term(1))), save,
                Call("delete", stream = v.stream(0))) + reads(Where(v.course(0))) + reads(Where(v.student(0)))
        },
    )

    /** What a session of each tenant leaves and reads: one tag value under two tenants. */
    private val tenantScripts: List<Pair<String, (Values) -> List<Call>>> = listOf(
        "one tag value of two tenants" to { v ->
            listOf(open(RED), start(v.stream(0), taken("ann", v.course(0), v.course(1))), save, append(v.stream(0), dropped("ann", v.course(0), v.student(0))), save,
                open(BLUE), start(v.stream(0), taken("bea", v.course(0), v.course(1), v.course(2))), save) +
                listOf(RED, BLUE, null).flatMap { listOf(open(it)) + reads(Where(v.course(0))) + reads(Where(v.course(2))) }
        },
        "a stream of one tenant deleted" to { v ->
            listOf(open(RED), start(v.stream(0), taken("ann", v.course(0))), save, open(BLUE), start(v.stream(0), taken("bea", v.course(0))), save,
                Call("delete", stream = v.stream(0), of = RED)) + listOf(RED, BLUE).flatMap { listOf(open(it)) + reads(Where(v.course(0))) }
        },
    )

    /** One shape's schema and store. */
    private inner class Side(val shape: String) {
        val keyed = TagShapes.keyed(shape)
        val conjoined = TagShapes.conjoined(shape)
        val schema = InteropShapes.schemaFor(shape, "_scripts")
        lateinit var store: DocumentStore
        lateinit var ds: HikariDataSource

        fun open() {
            store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
            ds = dataSourceIn(schema)
            val v = values()
            run(listOf(append(v.stream(0), taken("warm", v.course(0))), save)) // the store's first use checks the schema
        }

        fun close() {
            if (::store.isInitialized) store.close()
            if (::ds.isInitialized) ds.close()
        }

        fun values() = Values(keyed)

        fun run(calls: List<Call>): List<Answer> {
            val sessions = HashMap<String, DocumentSession>()
            fun opened(tenant: String?) = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
            return calls.map { call ->
                val result = ArrayList<String?>()
                var error: String? = null
                val roundTrips = WireCounter.roundTripsOf {
                    try {
                        if (call.call == "open") {
                            sessions.remove(call.session)?.close()
                            sessions[call.session] = opened(call.tenant)
                        } else if (call.call == "delete") {
                            val clean = store.advanced.clean
                            if (keyed) clean.deleteSingleEventStream(call.stream!!, call.of) else clean.deleteSingleEventStream(UUID.fromString(call.stream), call.of)
                        } else {
                            val session = sessions.getOrPut(call.session) { opened(null) }
                            val scope = if (call.tenant == null) session else session.forTenant(call.tenant)
                            made(call, scope, result)
                        }
                    } catch (e: Exception) {
                        error = e.javaClass.simpleName.replace("IllegalArgumentException", "ArgumentException").replace("IllegalStateException", "InvalidOperationException")
                    }
                }
                Answer(call.call, result, error, roundTrips.takeIf { error == null && call.call !in UNCOUNTED })
            }.also { sessions.values.forEach { it.close() } }
        }

        private fun made(call: Call, session: DocumentSession, result: ArrayList<String?>) {
            val events = session.events
            when (call.call) {
                "start" -> if (keyed) events.startStream(call.stream!!, *data(call, events)) else events.startStream(UUID.fromString(call.stream), *data(call, events))
                "append" -> if (keyed) events.append(call.stream!!, *data(call, events)) else events.append(UUID.fromString(call.stream), *data(call, events))
                "save" -> session.saveChanges()
                "query" -> (if (call.tags == true) events.queryByTags(where(call), true) else events.queryByTags(where(call))).mapTo(result, ::text)
                "exists" -> result.add(yes(events.eventsExist(where(call))))
                "aggregate" -> result.add(text(events.aggregateByTags(SeatRoster::class.java, where(call))))
                "batch" -> {
                    val batch = session.createBatchQuery()
                    val queried = batch.events.queryByTags(where(call))
                    val folded = batch.events.aggregateByTags(SeatRoster::class.java, where(call))
                    val found = batch.events.eventsExist(where(call))
                    batch.execute()
                    queried.get().mapTo(result, ::text)
                    result.add(text(folded.get()))
                    result.add(yes(found.get()))
                }
                "events" -> {
                    val query = EventQuery.builder().pageSize(1000).includeTags(call.tags == true)
                    if (call.where != null) query.tagConditions(where(call))
                    call.values?.forEach { query.tagValue(it.type, it.value) }
                    val page = events.queryEvents(query.build())
                    result.add("total ${page.totalCount()}")
                    page.events().mapTo(result, ::text)
                }
                else -> error("No call named ${call.call}")
            }
        }

        /** The tag rows and the version rows of a run, each version as its place among the run's. */
        fun rows(v: Values): List<String> = ds.connection.use { c ->
            val out = ArrayList<String>()
            for (type in listOf("student", "course", "term", "ledger", "room", "day")) {
                val names = v.tags(type).toMap()
                c.prepareStatement(
                    "select t.value::text, coalesce(to_jsonb(t) ->> 'tenant_id', ''), e.tenant_id, e.data::text, e.version from mt_event_tag_$type t " + // sql-gate: one of the six names above
                        "join mt_events e on e.seq_id = t.seq_id where t.value::text = any(?)",
                ).use { s ->
                    s.setArray(1, c.createArrayOf("text", names.keys.toTypedArray()))
                    s.executeQuery().use { rs ->
                        while (rs.next()) out.add(v.anonymous("$type:${rs.getString(1)} ${rs.getString(2)} on v${rs.getInt(5)} of ${rs.getString(3)}"))
                    }
                }
            }
            out.sort()
            c.prepareStatement("select tag_table, tag_value, tenant_id from mt_dcb_tag_version where tag_value = any(?) order by version").use { s ->
                s.setArray(1, c.createArrayOf("text", listOf("student", "course", "term", "ledger", "room", "day").flatMap { v.tags(it) }.map { it.first }.toTypedArray()))
                s.executeQuery().use { rs ->
                    while (rs.next()) {
                        val (table, value) = rs.getString(1) to rs.getString(2)
                        val type = table.substringBefore(':')
                        // two tag types may share a value of this run (a term and a room), and only one of them is the row's
                        if (v.tags(type).any { it.first == value }) out.add("version of ${v.anonymous("$type:$value")} in $table for ${rs.getString(3)}")
                    }
                }
            }
            out
        }

        private fun data(call: Call, events: EventStoreOperations): Array<Any> = call.events!!.map { e ->
            val data: Any = when (e.kind) {
                "taken" -> SeatTaken(e.who)
                "dropped" -> SeatDropped(e.who)
                "moved" -> SeatMoved(e.who, TagStudent(UUID.fromString(e.student)), TagCourse(e.course!!))
                "noted" -> SeatNoted(e.who, e.course!!)
                else -> error("No event ${e.kind}")
            }
            if (e.tags == null) data else events.buildEvent(data).withTags(e.tags.map(::tagOf))
        }.toTypedArray()
    }

    private val UNCOUNTED = setOf("open", "delete")

    private fun tagOf(tag: Tag): Any = when (tag.type) {
        "student" -> TagStudent(UUID.fromString(tag.value))
        "course" -> TagCourse(tag.value)
        "term" -> TagTerm(tag.value.toInt())
        "ledger" -> TagLedger(tag.value.toLong())
        "room" -> TagRoom(tag.value.toShort())
        "day" -> TagDay(LocalDate.parse(tag.value))
        else -> error("No tag type ${tag.type}")
    }

    private fun where(call: Call): EventTagQuery = EventTagQuery.fromConditions(call.where!!.map { w ->
        val tag = tagOf(w.tag)
        val type = when (w.event) { null -> null; "taken" -> SeatTaken::class.java; "dropped" -> SeatDropped::class.java; "moved" -> SeatMoved::class.java; else -> SeatNoted::class.java }
        EventTagQueryCondition(type, tag.javaClass, tag)
    })

    private fun yes(found: Boolean) = if (found) "yes" else "no"
    private fun text(x: SeatRoster?): String? = x?.let { "taken ${it.taken}, dropped ${it.dropped}, moved ${it.moved}" }
    private fun text(e: EventEnvelope<*>): String {
        val who = when (val d = e.data()) { is SeatTaken -> d.who; is SeatDropped -> d.who; is SeatMoved -> d.who; is SeatNoted -> d.who; else -> "?" }
        return "${e.eventTypeName()} $who of ${e.tenantId()} v${e.version()} tags ${text(e.tags())}"
    }
    private fun text(tags: Collection<EventTag>?): String = tags?.map { tag ->
        when (val x = tag.value()) {
            is TagStudent -> "student:${x.value}"
            is TagCourse -> "course:${x.value}"
            is TagTerm -> "term:${x.value}"
            is TagLedger -> "ledger:${x.value}"
            is TagRoom -> "room:${x.value}"
            is TagDay -> "day:${x.value}"
            else -> error("No tag $x")
        }
    }?.sorted()?.toString() ?: "unread"

    private fun answersOf(script: JsonNode): List<Answer> = script["answers"].items().map { answer ->
        val call = answer["call"].asString()
        val error = answer["error"].takeUnless { it.isNull }?.asString()?.replace("MartenCommandException", "CommandException")
        val commands = answer["commands"].asInt()
        Answer(call, answer["result"].items().map { if (it.isNull) null else it.asString() }, error,
            (if (call == "save" && commands > 0) commands + 1 else commands).takeIf { error == null && call !in UNCOUNTED })
    }

    private fun dotnet(side: Side, scripts: List<List<Call>>): List<List<Answer>> {
        val input = DotnetHarness.json.writeValueAsString(mapOf("scripts" to scripts.map { calls -> mapOf("calls" to calls.map { it.json() }) }))
        return DotnetHarness.run("tag-calls", side.shape, side.schema, input)["scripts"].items().map(::answersOf)
    }

    private val sides = TagShapes.names.map { Side(it) }

    @BeforeAll
    fun createSchemas() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.batch(sides.map { DotnetHarness.Call("create-schema", it.shape, it.schema) })
        sides.forEach { it.open() }
    }

    @AfterAll
    fun close() = sides.forEach { it.close() }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun tagged_events_answer_the_same_and_leave_the_same_rows_on_both_runtimes(shape: String) {
        val side = sides.single { it.shape == shape }
        val scripts = if (side.conjoined) this.scripts + tenantScripts else this.scripts
        val theirs = scripts.map { side.values() }
        val mine = scripts.map { side.values() }
        val differences = ArrayList<String>()
        val measured = TreeMap<String, Int>()

        fun compare(what: String, values: Values, expected: List<Answer>, otherValues: Values, actual: List<Answer>) {
            for ((n, answer) in expected.withIndex()) {
                val marten = answer.copy(result = answer.result.map { it?.let(values::anonymous) })
                val jvm = actual[n].copy(result = actual[n].result.map { it?.let(otherValues::anonymous) })
                measured.merge("${answer.call}: Marten ${answer.error ?: answer.cost}, the JVM ${jvm.error ?: jvm.cost}", 1, Int::plus)
                val fewer = marten.cost != null && (jvm.cost ?: Int.MAX_VALUE) <= marten.cost
                if (marten != (if (fewer) jvm.copy(cost = marten.cost) else jvm)) differences.add("$what, call ${n + 1}:\n  Marten $marten\n  JVM    $jvm")
            }
        }

        val written = dotnet(side, scripts.mapIndexed { i, (_, calls) -> calls(theirs[i]) })
        for ((i, script) in scripts.withIndex()) {
            compare(script.first, theirs[i], written[i], mine[i], side.run(script.second(mine[i])))
            val rowsOfDotnet = side.rows(theirs[i])
            val rowsOfJvm = side.rows(mine[i])
            assertTrue(rowsOfDotnet.isNotEmpty(), script.first)
            if (rowsOfDotnet != rowsOfJvm) differences.add("${script.first}, rows:\n  Marten $rowsOfDotnet\n  JVM    $rowsOfJvm")
        }

        // and each reads what the other wrote
        fun reading(values: List<Values>) = scripts.mapIndexed { i, (_, calls) -> calls(values[i]).filter { it.reads || it.call == "open" } }
        val readByDotnet = dotnet(side, reading(mine))
        for ((i, script) in scripts.withIndex())
            compare("${script.first}, read by the other", mine[i], readByDotnet[i], theirs[i], side.run(reading(theirs)[i]))

        Results.line("tag-script-interop", "- $shape: ${scripts.size} scripts written by each and read by both, ${differences.size} differences. Calls by cost: $measured")
        assertEquals("", differences.joinToString("\n"))
    }

    // =========== What Marten 10.7.0 does otherwise. Each test asserts both halves.

    private fun both(shape: String, script: (Values) -> List<Call>): Pair<List<Answer>, List<Answer>> {
        val side = sides.single { it.shape == shape }
        val theirs = side.values()
        val mine = side.values()
        fun List<Answer>.anonymous(v: Values) = map { a -> a.copy(result = a.result.map { it?.let(v::anonymous) }) }
        return dotnet(side, listOf(script(theirs))).single().anonymous(theirs) to side.run(script(mine)).anonymous(mine)
    }

    /** Marten joins the table of every tag type in the query, so an event with one of the tags is not found. */
    @Test
    fun events_exist_over_two_tag_types_misses_an_event_with_one_of_them_on_marten() {
        val (marten, jvm) = both(TagShapes.GUIDS) { v ->
            val either = by(v.student(0), v.course(0)).asList()
            listOf(append(v.stream(0), taken("ann", v.student(0))), save, Call("query", where = either), Call("exists", where = either))
        }

        assertEquals(listOf("no"), marten.last().result)
        assertEquals(listOf("yes"), jvm.last().result)
        assertEquals(1, marten[2].result.size, "Marten's own query finds it")
        assertEquals(marten[2].result, jvm[2].result)
    }

    /** Marten writes the day itself and asks for it with a parameter that Npgsql sends as an infinite date. */
    @Test
    fun an_event_tagged_with_the_first_or_the_last_day_is_not_found_on_marten() {
        for (day in listOf("0001-01-01", "9999-12-31")) {
            val (marten, jvm) = both(TagShapes.GUIDS) { v ->
                listOf(append(v.stream(0), taken("ann", v.course(0), Tag("day", day))), save, Call("exists", where = listOf(Where(Tag("day", day)))),
                    Call("events", values = listOf(v.course(0)), tags = true))
            }

            assertEquals(listOf("no"), marten[2].result, day)
            assertEquals(listOf("yes"), jvm[2].result, day)
            assertEquals(marten[3].result, jvm[3].result, "the row is the same")
            assertTrue(day in marten[3].result[1]!!)
        }
    }

    /**
     * Marten writes the second tag of one type by the event's id and the *session's* tenant, so for an event appended
     * through `ForTenant` the tag is written nowhere.
     */
    @Test
    fun the_second_tag_of_one_type_is_lost_for_a_nested_tenant_on_marten() {
        val (marten, jvm) = both(TagShapes.CONJOINED) { v ->
            listOf(open(null), append(v.stream(0), taken("ann", v.course(0), v.course(1))).copy(tenant = RED), save, open(RED),
                Call("query", where = listOf(Where(v.course(0))), tags = true), Call("query", where = listOf(Where(v.course(1))), tags = true))
        }

        assertEquals(listOf("seat_taken ann of red v1 tags [course 0]"), marten[4].result)
        assertEquals(emptyList<String>(), marten[5].result)
        assertEquals(listOf("seat_taken ann of red v1 tags [course 0, course 1]"), jvm[4].result)
        assertEquals(jvm[4].result, jvm[5].result)
    }
}
