package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.EventTag
import net.jasperfx.events.tags.EventBoundary
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.EventTagQueryCondition
import net.jasperfx.events.tags.TagValueQuery
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.events.EventStoreOperations
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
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

        val SEQUENCE = Regex("seq(?:uence)? (\\d+)")
        // a record's text on .NET, a data class's on the JVM
        val TAG_IN_MESSAGE = Regex("Tag(\\w+)(?: \\{ Value = |\\(value=)(.+?)(?: \\}|\\))")
        val DAY_IN_MESSAGE = Regex("TagDay=")

        const val RED = "red"
        const val BLUE = "blue"

        @JvmStatic
        fun shapes(): List<String> = TagShapes.names
    }

    /** One run's streams and tag values, each written back as its name, so that two runs compare. */
    private class Values(val keyed: Boolean) {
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

        fun anonymous(text: String): String = names.entries.fold(text) { t, (key, name) -> t.replace(key, name) }

        /** The answers with the names of the tag values, each sequence number as its place among the script's, and a tag in a message as both write it. */
        fun anonymous(answers: List<Answer>): List<Answer> {
            val sequences = answers.flatMap { a -> a.result.flatMap { r -> SEQUENCE.findAll(r ?: "").map { it.groupValues[1].toLong() } } }.filter { it > 0 }.toSortedSet().toList()
            return answers.map { a ->
                a.copy(result = a.result.map { text ->
                    text?.let(::anonymous)
                        ?.replace(SEQUENCE) { "seq " + (sequences.indexOf(it.groupValues[1].toLong()) + 1) }
                        ?.replace(DAY_IN_MESSAGE, "day:")
                        ?.replace(TAG_IN_MESSAGE) { m -> m.groupValues[1].lowercase() + ":" + m.groupValues[2] }
                        ?.let { t -> names.entries.fold(t) { all, (key, name) -> all.replace(key, name) } }
                })
            }
        }
        fun tags(type: String): List<Pair<String, String>> = names.entries.filter { it.key.startsWith("$type:") }.map { it.key.substringAfter(':') to it.value }
    }

    private data class Tag(val type: String, val value: String)
    private data class Where(val tag: Tag, val event: String? = null)
    private data class Event(val kind: String, val who: String, val tags: List<Tag>?, val student: String? = null, val course: String? = null)
    private data class Call(
        val call: String, val session: String = "a", val tenant: String? = null, val stream: String? = null, val events: List<Event>? = null,
        val where: List<Where>? = null, val values: List<Tag>? = null, val tags: Boolean? = null, val of: String? = null,
        val type: String? = null, val prefix: String? = null, val after: String? = null, val size: Int? = null,
    ) {
        val reads: Boolean get() = call in setOf("query", "exists", "aggregate", "batch", "events", "values")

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
            type?.let { put("type", it) }
            prefix?.let { put("prefix", it) }
            after?.let { put("after", it) }
            this@Call.size?.let { put("size", it) } // the map has a size of its own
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

    /** The next values of a type behind [tag], of one tenant or of every one. Other runs leave values behind the last of a script's. */
    private fun values(tag: Tag, of: String? = null, size: Int = 2) = Call("values", type = tag.type, after = tag.value, size = size, of = of)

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
        "the values of each tag type" to { v ->
            val kinds: List<(Int) -> Tag> = listOf(v::student, v::course, v::term, v::ledger, v::room, v::day)
            // the second and the third value of a type are the ones listed, the third on two events
            listOf(append(v.stream(0), *(0..3).map { n -> taken("ann", *kinds.map { it(n) }.toTypedArray()) }.toTypedArray()),
                append(v.stream(1), dropped("bob", *kinds.map { it(2) }.toTypedArray())), save) +
                kinds.map { values(it(0)) } +
                listOf(v.student(1), v.course(3)).map { Call("values", type = it.type, prefix = it.value.uppercase()) } +
                Call("values", type = "course", prefix = v.course(0).value.dropLast(1), size = 3) +
                Call("values", type = "day", prefix = v.day(3).value) + Call("values", type = "nothing")
        },
        "streams named by a tag" to { v ->
            fun named(n: Int) = if (v.keyed) v.course(n) else v.student(n)
            listOf(fetch(*by(named(0))), decide(taken("ann", named(0), v.term(0)), dropped("ann", named(0))), save, fetch(*by(named(0))), decide(taken("bob", named(0))), save,
                start(named(1).value, taken("cal", named(1))), save, fetch(*by(named(1))), decide(taken("dot", v.day(0), named(1))), save,
                fetch(*by(v.term(0))), decide(taken("eve", v.term(0))), save, decide(taken("fay", named(0), named(1)))) +
                reads(Where(named(0))) + reads(Where(named(1))) + reads(Where(v.term(0)))
        },
        "a stream that is deleted" to { v ->
            listOf(start(v.stream(0), taken("ann", v.course(0), v.student(0))), start(v.stream(1), taken("bob", v.course(0), v.day(1), v.term(1))), save,
                Call("delete", stream = v.stream(0))) + reads(Where(v.course(0))) + reads(Where(v.student(0)))
        },
    )

    private val eject = Call("eject")
    private fun fetch(vararg where: Where) = Call("fetch", where = where.asList())
    private fun decide(vararg events: Event) = Call("decide", events = events.asList())
    private fun Call.by(session: String) = copy(session = session)

    /** Decisions on a boundary, and what they lose to: session `b` is the other one. */
    private val boundaryScripts: List<Pair<String, (Values) -> List<Call>>> = listOf(
        "a boundary nobody else moves" to { v ->
            listOf(append(v.stream(0), taken("ann", v.course(0), v.student(0))), save, fetch(*by(v.course(0))), decide(dropped("ann", v.course(0), v.student(0))), save,
                // the same handle again, after its save, and a boundary nothing was appended through
                decide(taken("bob", v.course(0))), save, fetch(*by(v.course(0), v.student(1))), save) + reads(Where(v.course(0)))
        },
        "a boundary that lost and is given up" to { v ->
            listOf(append(v.stream(0), taken("ann", v.course(0))), save, fetch(*by(v.course(0), v.student(0))),
                append(v.stream(1), taken("bob", v.course(0)), dropped("bob", v.course(0), v.student(9))).by("b"), save.by("b"),
                decide(taken("cal", v.course(0), v.student(0))), save, eject, save,
                fetch(*by(v.course(0), v.student(0))), decide(taken("cal", v.course(0), v.student(0))), save) + reads(Where(v.course(0)))
        },
        "an empty boundary that lost" to { v ->
            listOf(fetch(*by(v.course(0), v.student(0), v.term(0))), append(v.stream(0), taken("ann", v.student(0), v.term(0))).by("b"), save.by("b"),
                decide(taken("bob", v.course(1))), save)
        },
        "an event of a type the condition does not name" to { v ->
            listOf(append(v.stream(0), taken("ann", v.course(0)), dropped("ann", v.course(0))), save, fetch(Where(v.course(0), "taken")),
                append(v.stream(1), dropped("bob", v.course(0))).by("b"), save.by("b"), decide(taken("cal", v.course(0))), save) + reads(Where(v.course(0)))
        },
        "an event of a type the condition names" to { v ->
            listOf(fetch(Where(v.course(0), "taken"), Where(v.course(0), "moved"), Where(v.student(1), "dropped")),
                append(v.stream(1), moved("bob", v.student(0), v.course(0)), dropped("bob", v.student(1))).by("b"), save.by("b"), decide(taken("cal", v.course(0))), save)
        },
        "the same boundary fetched twice" to { v ->
            listOf(fetch(*by(v.course(0))), fetch(*by(v.course(0), v.student(0))), decide(taken("ann", v.course(0))), save,
                fetch(*by(v.course(0))), append(v.stream(1), taken("bob", v.course(0))).by("b"), save.by("b"), fetch(*by(v.course(0))), decide(taken("cal", v.course(0))), save)
        },
        "a save of nothing, and pending changes given up" to { v ->
            listOf(fetch(*by(v.course(0))), save, append(v.stream(1), taken("bob", v.course(0))).by("b"), save.by("b"), decide(taken("ann", v.course(0))), save,
                fetch(*by(v.course(1))), eject, append(v.stream(1), taken("bob", v.course(1))).by("b"), save.by("b"), decide(taken("ann", v.course(1))), save)
        },
        "an append beside the boundary, not through it" to { v ->
            listOf(fetch(*by(v.course(0))), append(v.stream(1), taken("bob", v.course(0))).by("b"), save.by("b"), append(v.stream(0), taken("ann")), save, save)
        },
        "crossed boundaries" to { v ->
            listOf(fetch(*by(v.course(0))), fetch(*by(v.student(0))).by("b"), decide(taken("ann", v.student(0))), decide(taken("bob", v.course(0))).by("b"), save, save.by("b"))
        },
        "boundaries that read one tag and append under others" to { v ->
            listOf(fetch(*by(v.course(0))), fetch(*by(v.course(0))).by("b"), decide(taken("ann", v.student(0))), decide(taken("bob", v.student(1))).by("b"), save, save.by("b"))
        },
        "a boundary over a stream that is deleted" to { v ->
            listOf(append(v.stream(0), taken("ann", v.course(0))), save, fetch(*by(v.course(0))), Call("delete", stream = v.stream(0)), decide(taken("bob", v.course(0))), save)
        },
        "every kind of tag value moved" to { v ->
            val tags = arrayOf(v.student(0), v.course(0), v.term(0), v.ledger(0), v.room(0), v.day(0))
            listOf(fetch(*by(*tags)), append(v.stream(1), taken("bob", *tags)).by("b"), save.by("b"), decide(taken("ann", *tags)), save)
        },
        "several tags of one type through a boundary" to { v ->
            listOf(fetch(*by(v.student(0), v.student(1))), decide(taken("ann", v.student(0), v.student(1), v.student(2))), save, fetch(*by(v.student(2))).by("b"),
                fetch(*by(v.student(1))), decide(dropped("ann", v.student(1), v.student(2))), save, decide(taken("bob", v.student(3))).by("b"), save.by("b"))
        },
        "tags of members and of a rule through a boundary" to { v ->
            listOf(fetch(*by(v.course(0))), decide(noted("ann", v.course(0)), moved("ann", v.student(0), v.course(0))), save, fetch(*by(v.course(0))),
                append(v.stream(1), noted("bob", v.course(0))).by("b"), save.by("b"), decide(noted("cal", v.course(0))), save) + reads(Where(v.course(0)))
        },
        "an event no tag can be inferred for" to { v ->
            listOf(fetch(*by(v.course(0))), decide(Event("taken", "ann", null)), save)
        },
    )

    /** Boundaries of a session of each tenant over one tag value. */
    private val tenantBoundaryScripts: List<Pair<String, (Values) -> List<Call>>> = listOf(
        "another tenant's append" to { v ->
            listOf(open(RED), open(BLUE, "b"), append(v.stream(0), taken("ann", v.course(0))), save, fetch(*by(v.course(0))),
                append(v.stream(0), taken("bea", v.course(0))).by("b"), save.by("b"), decide(dropped("ann", v.course(0))), save)
        },
        "the same tenant's append" to { v ->
            listOf(open(RED), open(RED, "b"), append(v.stream(0), taken("ann", v.course(0))), save, fetch(*by(v.course(0))),
                append(v.stream(1), taken("bea", v.course(0))).by("b"), save.by("b"), decide(dropped("ann", v.course(0))), save)
        },
    )

    /** What a session of each tenant leaves and reads: one tag value under two tenants. */
    private val tenantScripts: List<Pair<String, (Values) -> List<Call>>> = listOf(
        "one tag value of two tenants" to { v ->
            listOf(open(RED), start(v.stream(0), taken("ann", v.course(0), v.course(1))), save, append(v.stream(0), dropped("ann", v.course(0), v.student(0))), save,
                open(BLUE), start(v.stream(0), taken("bea", v.course(0), v.course(1), v.course(2))), save) +
                listOf(RED, BLUE, null).flatMap { listOf(open(it)) + reads(Where(v.course(0))) + reads(Where(v.course(2))) }
        },
        "the values of each tenant" to { v ->
            val before = v.term(0)
            listOf(open(RED), append(v.stream(0), taken("ann", v.term(1), v.term(2))), save, open(BLUE), append(v.stream(0), taken("bea", v.term(2), v.term(3)), taken("ben", v.term(2))), save) +
                listOf(values(before, RED, 1), values(before, BLUE, 1), values(before), values(before, "nobody"))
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
            val boundaries = HashMap<String, EventBoundary<SeatRoster>>()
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
                        } else if (call.call == "values") {
                            val query = TagValueQuery.builder(call.type!!).tenantId(call.of).prefix(call.prefix).after(call.after).pageSize(call.size ?: 100).build()
                            val page = store.advanced.fetchTagValues(query)
                            page.values().mapTo(result) { "${call.type}:${it.value()} on ${it.eventCount()}, seq ${it.firstSequence()} to seq ${it.lastSequence()}" }
                            result.add("next ${page.nextAfter()?.let { "${call.type}:$it" } ?: "none"}")
                        } else {
                            val session = sessions.getOrPut(call.session) { opened(null) }
                            val scope = if (call.tenant == null) session else session.forTenant(call.tenant)
                            made(call, scope, boundaries, result)
                        }
                    } catch (e: DcbConcurrencyException) {
                        error = "DcbConcurrencyException"
                        val found = e.conflictingSequence?.let { "seq $it" } ?: "no event"
                        result.add("after seq ${e.lastSeenSequence}: $found ${e.conflictingEventType ?: "of no type"} ${text(e.conflictingTags)}")
                        result.add(e.message)
                    } catch (e: Exception) {
                        error = e.javaClass.simpleName.replace("IllegalArgumentException", "ArgumentException").replace("IllegalStateException", "InvalidOperationException")
                    }
                }
                Answer(call.call, result, error, roundTrips.takeIf { error == null && call.call !in UNCOUNTED })
            }.also { sessions.values.forEach { it.close() } }
        }

        private fun made(call: Call, session: DocumentSession, boundaries: MutableMap<String, EventBoundary<SeatRoster>>, result: ArrayList<String?>) {
            val events = session.events
            when (call.call) {
                "start" -> if (keyed) events.startStream(call.stream!!, *data(call, events)) else events.startStream(UUID.fromString(call.stream), *data(call, events))
                "append" -> if (keyed) events.append(call.stream!!, *data(call, events)) else events.append(UUID.fromString(call.stream), *data(call, events))
                "save" -> session.saveChanges()
                "eject" -> session.ejectAllPendingChanges()
                "fetch" -> {
                    val boundary = events.fetchForWritingByTags(SeatRoster::class.java, where(call))
                    boundaries[call.session] = boundary
                    result.add(text(boundary.aggregate()))
                    result.add("seq ${boundary.lastSeenSequence()}")
                    boundary.events().mapTo(result, ::text)
                }
                "decide" -> boundaries.getValue(call.session).appendMany(*data(call, events))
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

    private val LEAVE_NOTHING = setOf("an event no tag can be inferred for", "a boundary over a stream that is deleted")
    // Marten lists tag values on a connection the console does not count; `EventTagValueTests` counts the JVM's
    private val UNCOUNTED = setOf("open", "delete", "values")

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
        // JasperFx ends a message with a link to its documentation
        Answer(call, answer["result"].items().map { if (it.isNull) null else it.asString().substringBefore("\nSee https://") }, error,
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
        // the scripts with a save that fails are last: see `settled`
        val scripts = if (side.conjoined) this.scripts + tenantScripts + boundaryScripts + tenantBoundaryScripts else this.scripts + boundaryScripts
        val theirs = scripts.map { side.values() }
        val mine = scripts.map { side.values() }
        val differences = ArrayList<String>()
        val measured = TreeMap<String, Int>()
        // A failed save writes its tombstones in the background, on both runtimes, and either counter counts them with
        // whatever call comes next. So a cost is compared until the first failed save of a run.
        var settled = true

        fun compare(what: String, values: Values, expected: List<Answer>, otherValues: Values, actual: List<Answer>) {
            val named = otherValues.anonymous(actual)
            for ((n, answer) in values.anonymous(expected).withIndex()) {
                if (answer.call == "save" && answer.error != null) settled = false
                val marten = if (settled) answer else answer.copy(cost = null)
                val jvm = if (settled) named[n] else named[n].copy(cost = null)
                measured.merge("${marten.call}: Marten ${marten.error ?: marten.cost}, the JVM ${jvm.error ?: jvm.cost}", 1, Int::plus)
                val fewer = marten.cost != null && (jvm.cost ?: Int.MAX_VALUE) <= marten.cost
                if (marten != (if (fewer) jvm.copy(cost = marten.cost) else jvm)) differences.add("$what, call ${n + 1}:\n  Marten $marten\n  JVM    $jvm")
            }
        }

        val written = dotnet(side, scripts.mapIndexed { i, (_, calls) -> calls(theirs[i]) })
        for ((i, script) in scripts.withIndex()) {
            compare(script.first, theirs[i], written[i], mine[i], side.run(script.second(mine[i])))
            val rowsOfDotnet = side.rows(theirs[i])
            val rowsOfJvm = side.rows(mine[i])
            assertTrue(rowsOfDotnet.isNotEmpty() || script.first in LEAVE_NOTHING, script.first)
            if (rowsOfDotnet != rowsOfJvm) differences.add("${script.first}, rows:\n  Marten $rowsOfDotnet\n  JVM    $rowsOfJvm")
        }

        // and each reads what the other wrote
        fun reading(values: List<Values>) = scripts.mapIndexed { i, (_, calls) -> calls(values[i]).filter { it.reads || it.call == "open" } }
        val readByDotnet = dotnet(side, reading(mine))
        settled = true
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
        return theirs.anonymous(dotnet(side, listOf(script(theirs))).single()) to mine.anonymous(side.run(script(mine)))
    }

    /** Marten joins the table of every tag type in the query, so an event with one of the tags is not found. JasperFx/marten#6487. */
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

    /** Marten writes the day itself and asks for it with a parameter that Npgsql sends as an infinite date. JasperFx/marten#6488. */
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
     * through `ForTenant` the tag is written nowhere (JasperFx/marten#6486). Under `Quick` a start writes every tag that way.
     */
    @ParameterizedTest
    @ValueSource(strings = [TagShapes.CONJOINED, TagShapes.CONJOINED_KEYS_QUICK])
    fun the_second_tag_of_one_type_is_lost_for_a_nested_tenant_on_marten(shape: String) {
        val (marten, jvm) = both(shape) { v ->
            listOf(open(null), append(v.stream(0), taken("ann", v.course(0), v.course(1))).copy(tenant = RED), save, open(RED),
                Call("query", where = listOf(Where(v.course(0))), tags = true), Call("query", where = listOf(Where(v.course(1))), tags = true))
        }

        assertEquals(listOf("seat_taken ann of red v1 tags [course 0]"), marten[4].result)
        assertEquals(emptyList<String>(), marten[5].result)
        assertEquals(listOf("seat_taken ann of red v1 tags [course 0, course 1]"), jvm[4].result)
        assertEquals(jvm[4].result, jvm[5].result)

        val (martenStart, jvmStart) = both(shape) { v ->
            listOf(open(null), start(v.stream(0), taken("ann", v.course(0), v.course(1))).copy(tenant = RED), save, open(RED),
                Call("query", where = listOf(Where(v.course(0))), tags = true), Call("query", where = listOf(Where(v.course(1))), tags = true))
        }
        assertEquals(if (shape == TagShapes.CONJOINED) listOf("seat_taken ann of red v1 tags [course 0]") else emptyList(), martenStart[4].result)
        assertEquals(emptyList<String>(), martenStart[5].result)
        assertEquals(jvm.takeLast(2).map { it.result }, jvmStart.takeLast(2).map { it.result })
    }

    /**
     * Marten writes the version rows of a save, and checks those of a boundary, for the tenant of the *session* that is
     * saved, whatever tenant its `ForTenant` sessions wrote for. An append of `red` made that way moves no version a
     * boundary of `red` checks, and the boundary commits over it. The JVM's rows are the events' own tenant's. JasperFx/marten#6484.
     */
    @ParameterizedTest
    @ValueSource(strings = [TagShapes.CONJOINED, TagShapes.CONJOINED_KEYS_QUICK])
    fun an_append_through_a_nested_tenant_does_not_conflict_on_marten(shape: String) {
        val (marten, jvm) = both(shape) { v ->
            listOf(open(RED), open(null, "b"), fetch(*by(v.course(0))), append(v.stream(0), taken("bea", v.course(0))).copy(session = "b", tenant = RED),
                save.by("b"), decide(taken("ann", v.course(0))), save, Call("query", where = by(v.course(0)).asList()))
        }

        assertNull(marten[6].error)
        assertEquals(2, marten[7].result.size, "both events are stored")
        assertEquals("DcbConcurrencyException", jvm[6].error)
        assertEquals("after seq 0: seq 1 seat_taken [course 0]", jvm[6].result[0]!!.replace("course:", ""))
        assertEquals(1, jvm[7].result.size)
    }

    /** Two decisions on one boundary of `red`, each through `ForTenant`: Marten commits both, and the JVM one. JasperFx/marten#6484. */
    @ParameterizedTest
    @ValueSource(strings = [TagShapes.CONJOINED, TagShapes.CONJOINED_KEYS_QUICK])
    fun two_boundaries_of_nested_tenants_both_commit_on_marten(shape: String) {
        val (marten, jvm) = both(shape) { v ->
            fun Call.ofRed(session: String) = copy(session = session, tenant = RED)
            listOf(open(null), open(null, "b"), fetch(*by(v.course(0))).ofRed("a"), fetch(*by(v.course(0))).ofRed("b"),
                decide(taken("ann", v.course(0))).ofRed("a"), decide(taken("bea", v.course(0))).ofRed("b"), save, save.by("b"))
        }

        assertEquals(listOf(null, null), marten.takeLast(2).map { it.error })
        assertEquals(listOf(null, "DcbConcurrencyException"), jvm.takeLast(2).map { it.error })
    }

    /**
     * With single tenancy a tag's events are everybody's, and the version rows are still the session's tenant's: two
     * sessions that name different tenants both commit on one boundary (JasperFx/marten#6485). The JVM does what Marten does here; the rows
     * would differ otherwise.
     */
    @Test
    fun sessions_that_name_two_tenants_of_a_single_tenancy_store_both_commit() {
        val (marten, jvm) = both(TagShapes.GUIDS) { v ->
            listOf(open(RED), open(BLUE, "b"), fetch(*by(v.course(0))), fetch(*by(v.course(0))).by("b"), decide(taken("ann", v.course(0))),
                decide(taken("bea", v.course(0))).by("b"), save, save.by("b"))
        }

        assertEquals(listOf(null, null), marten.takeLast(2).map { it.error })
        assertEquals(marten.map { it.result to it.error }, jvm.map { it.result to it.error })
    }

    /**
     * A save that failed and is made again on the same session: Marten sends the event operations of the first attempt
     * once more beside the new ones. A stream that was to be started collides with itself, whatever the first failure
     * was, and an appended event is stored twice. The JVM makes the same save again.
     */
    @Test
    fun a_failed_save_made_again_sends_its_events_twice_on_marten() {
        val (marten, jvm) = both(TagShapes.GUIDS) { v ->
            listOf(fetch(*by(v.course(0))), append(v.stream(1), taken("bob", v.course(0))).by("b"), save.by("b"), decide(taken("cal", v.course(0))), save, save)
        }
        assertEquals(listOf("DcbConcurrencyException", "ExistingStreamIdCollisionException"), marten.takeLast(2).map { it.error })
        assertEquals(listOf("DcbConcurrencyException", "DcbConcurrencyException"), jvm.takeLast(2).map { it.error })

        val ds = sides.single { it.shape == TagShapes.GUIDS }.ds
        ds.connection.use { c ->
            c.createStatement().use {
                // Marten inserts the tag three times, at its failed save and twice at the next, and then the JVM twice
                it.execute("create sequence attempts")
                it.execute(
                    "create function fail_the_first_attempt() returns trigger language plpgsql set search_path from current as \$\$ begin " +
                        "if new.value like '%/77' and nextval('attempts') in (1, 4) then raise exception 'the first attempt' using errcode = '23514'; end if; return new; end \$\$",
                )
                it.execute("create trigger fail_the_first_attempt before insert on mt_event_tag_course for each row execute function fail_the_first_attempt()")
            }
        }
        try {
            val (twice, once) = both(TagShapes.GUIDS) { v ->
                listOf(append(v.stream(0), taken("ann", v.course(77))), save, save, Call("query", where = by(v.course(77)).asList()))
            }
            assertEquals(listOf("CommandException", null), twice.subList(1, 3).map { it.error })
            assertEquals(listOf("seat_taken ann of *DEFAULT* v1 tags unread", "seat_taken ann of *DEFAULT* v2 tags unread"), twice.last().result)
            assertEquals(listOf("CommandException", null), once.subList(1, 3).map { it.error })
            assertEquals(listOf("seat_taken ann of *DEFAULT* v1 tags unread"), once.last().result)
        } finally {
            ds.connection.use { c -> c.createStatement().use { it.execute("drop function fail_the_first_attempt() cascade; drop sequence attempts") } }
        }
    }
}
