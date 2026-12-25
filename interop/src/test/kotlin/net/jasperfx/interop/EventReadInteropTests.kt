package net.jasperfx.interop

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.PagedEvents
import net.jasperfx.events.StreamState
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.events.FetchStreamPlan
import net.jasperfx.marten.events.FetchStreamStatePlan
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The reads of a stream, of a stream's state and of one event, both ways against released .NET Marten (#44): ten
 * store configurations (the default append mode and `Quick`, each with no metadata setting and with all four, and
 * the default mode with the streams' aggregate registered as an inline snapshot; each for Guid ids and for string
 * keys), each in a schema .NET created.
 *
 * In each one Marten starts a stream and appends to it, starts a second one and archives it, and the JVM writes
 * the first stream again as its own. Then both runtimes make the same reads of the same rows, and the answers are
 * compared: `FetchStreamAsync` and `fetchStream` within fourteen bounds (a version, a first version, a time, and
 * combinations; zero, negative and past the end), `FetchStreamStateAsync` and `fetchStreamState`, `LoadAsync(Guid)`
 * and `load(id)` for every event, and `LoadAsync<T>` and `load(type, id)` for an event of the type, of another type
 * and for an id that is not stored. The streams read are Marten's, the JVM's, the archived one and one nobody wrote.
 *
 * The two streams hold times out of order on purpose: the second event of a start, and of an append under the
 * default mode, carries a timestamp of its own, years ahead. A timestamp bound is a filter and not a cut.
 *
 * **The JVM reads through a store that wrote none of the streams,** as each of the console's processes is one: a
 * store that started a stream of a type knows the type's alias from then on, on both runtimes, and a store that
 * did not finds it among its projections or not at all. So the state's aggregate type is compared between two
 * stores that have to find it, and the store that wrote is asked beside them.
 *
 * The console runs the ten configurations in two processes (`batch`).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventReadInteropTests {
    private companion object {
        const val SESSION = """"correlationId":"corr-s","causationId":"cause-s","userName":"user-s","headers":{"region":"eu"}"""
        const val OWN_TIMESTAMP = "2031-05-06T07:08:09.123456Z"

        /** The end of every string stream key of these tests: a key is a value, and is only ever bound. */
        const val QUOTED_SUFFIX = "-o'k"
    }

    private val file = "event-read-interop"

    /** The bounds of one `fetchStream`, Marten's three: zero and null are no bound. */
    data class Bound(val version: Long = 0, val timestamp: Instant? = null, val fromVersion: Long = 0) {
        fun json(): String = """{"version":$version,"fromVersion":$fromVersion""" + (if (timestamp == null) "" else ""","timestamp":"$timestamp"""") + "}"
    }

    /** What one stream is asked: its bounds, the events to load by id, and the events to load as a trip leg. */
    class Reads(val stream: String, val bounds: List<Bound>, val load: List<UUID>, val loadLegs: List<UUID>) {
        lateinit var dotnet: JsonNode

        fun step(quoted: String): String =
            """{"op":"reads","stream":$quoted,"bounds":[${bounds.joinToString(",") { it.json() }}],""" +
                """"load":[${load.joinToString(",") { "\"$it\"" }}],"loadLegs":[${loadLegs.joinToString(",") { "\"$it\"" }}]}"""
    }

    /** One store configuration: an append mode, the metadata settings all off or all on, and a stream identity. */
    inner class Config(val shape: String, val keyed: Boolean, val metadata: Boolean, val quick: Boolean, val registered: Boolean = false) {
        val schema = InteropShapes.schemaFor(shape, "_reads")
        val dotnetStream = newStream()
        val jvmStream = newStream()
        val archivedStream = newStream()
        val missingStream = newStream()

        /** The store that wrote the JVM's stream. */
        lateinit var writer: DocumentStore

        /** A store that wrote nothing: every read of the tests is its. */
        lateinit var store: DocumentStore
        lateinit var archivedIds: List<UUID>
        lateinit var reads: List<Reads>

        /** The queries over every stream, and Marten's answer to each. */
        lateinit var queries: List<Pair<String, EventQuery>>
        lateinit var queryAnswers: List<JsonNode>

        fun newStream(): String = if (keyed) "read/" + UUID.randomUUID() + QUOTED_SUFFIX else UUID.randomUUID().toString()

        fun quoted(stream: String): String = DotnetHarness.json.writeValueAsString(stream)

        fun open(): DocumentStore {
            writer = DocumentStore.forOptions(JvmStoreSchema.optionsFor(shape, schema, TestDataSource()))
            store = DocumentStore.forOptions(JvmStoreSchema.optionsFor(shape, schema, TestDataSource()))
            return writer
        }

        fun jvmEvents(stream: String, bound: Bound = Bound(), store: DocumentStore = this.store): List<EventEnvelope<*>> = store.querySession().use { session ->
            if (keyed) session.events.fetchStream(stream, bound.version, bound.timestamp, bound.fromVersion)
            else session.events.fetchStream(UUID.fromString(stream), bound.version, bound.timestamp, bound.fromVersion)
        }

        fun jvmState(stream: String, store: DocumentStore = this.store): StreamState? = store.querySession().use { session ->
            if (keyed) session.events.fetchStreamState(stream) else session.events.fetchStreamState(UUID.fromString(stream))
        }

        fun readsOf(stream: String): Reads = reads.single { it.stream == stream }

        fun live(): List<Reads> = listOf(readsOf(dotnetStream), readsOf(jvmStream))

        fun close() {
            if (::writer.isInitialized) writer.close()
            if (::store.isInitialized) store.close()
        }

        override fun toString(): String = shape
    }

    private val all: List<Config> = listOf(false, true).flatMap { keyed ->
        listOf(
            Config(EventOptionShapes.metadata(keyed, 0), keyed, metadata = false, quick = false),
            Config(EventOptionShapes.metadata(keyed, 15), keyed, metadata = true, quick = false),
            Config(EventOptionShapes.append(EventOptionShapes.QUICK, keyed), keyed, metadata = false, quick = true),
            Config(EventOptionShapes.append(EventOptionShapes.QUICK_METADATA, keyed), keyed, metadata = true, quick = true),
            Config(if (keyed) InteropShapes.EVENT_SLICE_STRING else InteropShapes.EVENT_SLICE, keyed, metadata = false, quick = false, registered = true),
        )
    }

    fun configs(): List<Config> = all

    private fun steps(steps: List<String>): String = """{"steps":[${steps.joinToString(",")}]}"""

    /** The bounds asked of a stream of five events whose third and fourth were stamped at [third] and [fourth]. */
    private fun boundsOf(third: Instant, fourth: Instant): List<Bound> {
        val own = Instant.parse(OWN_TIMESTAMP)
        return listOf(
            Bound(),
            Bound(version = 2),
            Bound(fromVersion = 3),
            Bound(version = 4, fromVersion = 2),
            Bound(version = 2, fromVersion = 3),
            Bound(version = -1),
            Bound(fromVersion = -1),
            Bound(version = 99),
            Bound(timestamp = third),
            Bound(timestamp = third.minus(1, ChronoUnit.MICROS)),
            Bound(timestamp = own),
            Bound(timestamp = own.minus(1, ChronoUnit.MICROS)),
            Bound(version = 4, timestamp = fourth, fromVersion = 2),
            Bound(timestamp = Instant.parse("2000-01-01T00:00:00Z")),
        )
    }

    /**
     * The queries asked of a store that holds Marten's stream of five events, the JVM's of five and an archived one
     * of two: each filter alone, the windows at and beside an event, the pages, and combinations.
     */
    private fun queriesOf(c: Config): List<Pair<String, EventQuery>> {
        val live = c.store.querySession().use { it.events.queryEvents(EventQuery.builder().pageSize(1000).build()) }.events()
        check(live.size == 10) { "${c.shape}: the store holds ${live.size} events that are not archived" }
        val sequences = live.map { it.sequence() }
        val third = live[2].timestamp()
        val own = Instant.parse(OWN_TIMESTAMP)
        // the names the rows carry, whatever the shape's naming
        val started = live.first { it.data() is TripStarted }.eventTypeName()
        val leg = live.first { it.data() is TripLeg }.eventTypeName()
        val ended = live.first { it.data() is TripEnded }.eventTypeName()
        fun wide(): EventQuery.Builder = EventQuery.builder().pageSize(1000)
        val otherForm = if (c.keyed) c.dotnetStream.uppercase() else "{" + c.dotnetStream.uppercase() + "}"
        val otherIdentity = if (c.keyed) UUID.randomUUID().toString() else "read/not-a-guid"

        return listOf(
            "no filter" to EventQuery.builder(),
            "the second page of three" to EventQuery.builder().pageNumber(2).pageSize(3),
            "page 0 of four" to EventQuery.builder().pageNumber(0).pageSize(4),
            "page -7 of four" to EventQuery.builder().pageNumber(-7).pageSize(4),
            "a page past the end" to EventQuery.builder().pageNumber(99).pageSize(3),
            "a page of no events" to EventQuery.builder().pageSize(0),
            "one type" to wide().eventTypeName(leg),
            "two types" to wide().eventTypeNames(started, ended),
            "a type and a list that repeats it and names an unknown one" to wide().eventTypeName(started).eventTypeNames(leg, "no_such_type", started),
            "a type nobody has" to wide().eventTypeName("no_such_type"),
            "Marten's stream" to wide().streamId(c.dotnetStream),
            "the JVM's stream" to wide().streamId(c.jvmStream),
            "the archived stream" to wide().streamId(c.archivedStream),
            "a stream nobody wrote" to wide().streamId(c.missingStream),
            "Marten's stream in upper case" + (if (c.keyed) "" else " and braces") to wide().streamId(otherForm),
            "a text of the other identity" to wide().streamId(otherIdentity),
            "a sequence window" to wide().sequenceFloor(sequences[2]).sequenceCeiling(sequences[6]),
            "a sequence floor" to wide().sequenceFloor(sequences[7]),
            "a sequence ceiling" to wide().sequenceCeiling(sequences[1]),
            "a sequence window of one event" to wide().sequenceFloor(sequences[4]).sequenceCeiling(sequences[4]),
            "an inverted sequence window" to wide().sequenceFloor(sequences[6]).sequenceCeiling(sequences[2]),
            "from the third event's time" to wide().timestampFrom(third),
            "to the third event's time" to wide().timestampTo(third),
            "to a microsecond before the third event's time" to wide().timestampTo(third.minus(1, ChronoUnit.MICROS)),
            "from the time some events were given" to wide().timestampFrom(own),
            "from a microsecond after it" to wide().timestampFrom(own.plus(1, ChronoUnit.MICROS)),
            "a window of that one time" to wide().timestampFrom(own).timestampTo(own),
            "before every event" to wide().timestampTo(Instant.parse("2000-01-01T00:00:00Z")),
            "the default tenant" to wide().tenantId("*DEFAULT*"),
            "another tenant" to wide().tenantId("other"),
            "a stream, a type, a window of sequences and one of times" to wide().streamId(c.jvmStream).eventTypeName(leg)
                .sequenceFloor(sequences[0]).sequenceCeiling(sequences[8]).timestampFrom(Instant.parse("2000-01-01T00:00:00Z")).timestampTo(own),
            "a stream and a type, the second page of one" to EventQuery.builder().streamId(c.dotnetStream).eventTypeName(leg).pageNumber(2).pageSize(1),
            "a correlation id" to wide().correlationId("corr-s"),
            "a correlation id nobody set" to wide().correlationId("corr-x"),
            "a causation id" to wide().causationId("cause-s"),
            "a user name" to wide().userName("user-s"),
            "a user name in another case" to wide().userName("USER-S"),
            "the three metadata values, a type and a stream" to wide().correlationId("corr-s").causationId("cause-s").userName("user-s")
                .eventTypeName(started).streamId(c.dotnetStream),
            "a negative page size" to EventQuery.builder().pageSize(-1),
        ).map { it.first to it.second.build() }
    }

    @BeforeAll
    fun writeAndRead() {
        DotnetHarness.assumeAvailable()
        Results.line(file, "# The reads of a stream, its state and one event, both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")

        // 1. Marten creates each schema, starts its stream and appends to it (the second event of each call with a
        //    timestamp of its own), and starts and archives a second stream
        val first = DotnetHarness.batch(all.flatMap { c ->
            val session = if (c.metadata) "$SESSION," else ""
            listOf(
                DotnetHarness.Call("create-schema", c.shape, c.schema),
                DotnetHarness.Call("event-calls", c.shape, c.schema, steps(listOf(
                    """{"op":"start","stream":${c.quoted(c.dotnetStream)},"aggregate":"trip",$session"events":[""" +
                        """{"kind":"started","rider":"ann","seats":2},{"kind":"leg","km":4,"own":{"timestamp":"$OWN_TIMESTAMP"}},{"kind":"ended","paid":true}]}""",
                    """{"op":"append","stream":${c.quoted(c.dotnetStream)},$session"events":[""" +
                        """{"kind":"leg","km":6},{"kind":"leg","km":7,"own":{"timestamp":"$OWN_TIMESTAMP"}}]}""",
                    """{"op":"start","stream":${c.quoted(c.archivedStream)},"aggregate":"trip",$session"events":[{"kind":"started","rider":"bea","seats":1},{"kind":"leg","km":9}]}""",
                    """{"op":"archive","stream":${c.quoted(c.archivedStream)}}""",
                ))),
            )
        })
        all.forEachIndexed { i, c ->
            val written = first[2 * i + 1]["steps"].items()
            for (step in written) assertTrue(step["ok"].asBoolean(), "Marten's write for ${c.shape}: $step")
            c.archivedIds = written[2]["events"].items().map { UUID.fromString(it["id"].asString()) }
        }

        // 2. the JVM writes the same stream into the schema Marten created, and says what is to be read
        for (c in all) {
            c.open().lightweightSession().use { session ->
                if (c.metadata) {
                    session.correlationId = "corr-s"
                    session.causationId = "cause-s"
                    session.lastModifiedBy = "user-s"
                    session.setHeader("region", "eu")
                }
                val started = arrayOf<Any>(TripStarted("ann", 2), TripLeg(4), TripEnded(true))
                val start = if (c.keyed) session.events.startStream(InteropKeyedTrip::class.java, c.jvmStream, *started)
                else session.events.startStream(InteropTrip::class.java, UUID.fromString(c.jvmStream), *started)
                start.events()[1].atTimestamp(Instant.parse(OWN_TIMESTAMP))
                session.saveChanges()

                val appended = arrayOf<Any>(TripLeg(6), TripLeg(7))
                val append = if (c.keyed) session.events.append(c.jvmStream, *appended) else session.events.append(UUID.fromString(c.jvmStream), *appended)
                append.events()[1].atTimestamp(Instant.parse(OWN_TIMESTAMP))
                session.saveChanges()
            }

            val nobody = UUID.randomUUID()
            c.reads = listOf(c.dotnetStream, c.jvmStream).map { stream ->
                val events = c.jvmEvents(stream, store = c.writer)
                check(events.size == 5) { "${c.shape}: $stream holds ${events.size} events" }
                Reads(stream, boundsOf(events[2].timestamp(), events[3].timestamp()), events.map { it.id() } + nobody,
                    loadLegs = listOf(events[1].id(), events[0].id(), nobody))
            } + Reads(c.archivedStream, listOf(Bound(), Bound(version = 1), Bound(fromVersion = 2)), c.archivedIds, loadLegs = listOf(c.archivedIds[1])) +
                Reads(c.missingStream, listOf(Bound(), Bound(version = 1)), emptyList(), emptyList())
        }

        // 3. Marten makes every read
        val second = DotnetHarness.batch(all.map { c ->
            DotnetHarness.Call("event-calls", c.shape, c.schema, steps(c.reads.map { it.step(c.quoted(it.stream)) }))
        })
        all.forEachIndexed { i, c ->
            val answers = second[i]["steps"].items()
            c.reads.forEachIndexed { r, reads ->
                assertTrue(answers[r]["ok"].asBoolean(), "Marten's reads of ${reads.stream} for ${c.shape}: ${answers[r]}")
                reads.dotnet = answers[r]
            }
        }

        // 4. and answers every query over the events of every stream
        for (c in all) c.queries = queriesOf(c)
        val third = DotnetHarness.batch(all.map { c ->
            DotnetHarness.Call("event-calls", c.shape, c.schema, steps(listOf(
                """{"op":"query","stream":"","queries":[${c.queries.joinToString(",") { eventQueryJson(it.second) }}]}""",
            )))
        })
        all.forEachIndexed { i, c ->
            val step = third[i]["steps"].items().single()
            assertTrue(step["ok"].asBoolean(), "Marten's queries for ${c.shape}: $step")
            c.queryAnswers = step["answers"].items()
            assertEquals(c.queries.size, c.queryAnswers.size)
        }
    }

    @AfterAll
    fun close() {
        for (c in all) c.close()
    }

    private fun instant(node: JsonNode): Instant = OffsetDateTime.parse(node.asString()).toInstant()

    private fun text(node: JsonNode?): String? = if (node == null || node.isNull) null else node.asString()

    // ---------------------------------------------------------------- a stream within its bounds

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `both runtimes read the same events of a stream within every bound`(c: Config) {
        for (reads in c.reads) {
            val answers = reads.dotnet["bounded"].items()
            assertEquals(reads.bounds.size, answers.size)
            reads.bounds.forEachIndexed { i, bound ->
                val dotnet = answers[i]["versions"].items().map { it.asLong() }
                val jvm = c.jvmEvents(reads.stream, bound).map { it.version() }
                assertEquals(dotnet, jvm, "${c.shape}, ${reads.stream}, $bound: Marten's FetchStreamAsync and the JVM's fetchStream")
            }
        }

        // and what Marten answers is what the bounds mean: checked on Marten's answers, which the JVM's equal
        for (reads in c.live()) {
            val versions = reads.dotnet["bounded"].items().map { answer -> answer["versions"].items().map { it.asLong() } }
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L), versions[0], "no bound")
            assertEquals(listOf(1L, 2L), versions[1], "up to version 2")
            assertEquals(listOf(3L, 4L, 5L), versions[2], "from version 3")
            assertEquals(listOf(2L, 3L, 4L), versions[3], "versions 2 to 4")
            assertEquals(emptyList<Long>(), versions[4], "a window that ends before it starts")
            assertEquals(emptyList<Long>(), versions[5], "a version of -1 is compared as it is")
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L), versions[6], "a first version of -1 is compared as it is")
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L), versions[7], "a version past the end")
            // the third event's own time: it is read, and the second, stamped years ahead, is not
            assertTrue(3L in versions[8] && 2L !in versions[8], "the time of the third event, inclusive: ${versions[8]}")
            assertFalse(3L in versions[9], "a microsecond before the third event: ${versions[9]}")
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L), versions[10], "the latest time any event carries")
            assertFalse(2L in versions[11], "a microsecond before the second event's own time: ${versions[11]}")
            assertTrue(versions[12].all { it in 2L..4L } && 2L !in versions[12], "versions 2 to 4 no later than the fourth: ${versions[12]}")
            assertEquals(emptyList<Long>(), versions[13], "before every event")
        }
        // an archived stream and a stream nobody wrote have no events to fetch, whatever the bound
        for (stream in listOf(c.archivedStream, c.missingStream)) {
            for (answer in c.readsOf(stream).dotnet["bounded"].items()) assertEquals(0, answer["versions"].size(), "$stream: $answer")
        }

        if (!c.keyed) {
            val versions = c.readsOf(c.jvmStream).dotnet["bounded"].items().map { answer -> answer["versions"].items().map { it.asLong() } }
            Results.line(file, "- `${c.shape}`: fourteen bounds over each of four streams answer the same from `FetchStreamAsync` and `fetchStream`. " +
                "Of the JVM's stream, the events no later than its third event's time: ${versions[8]}; a microsecond earlier: ${versions[9]}; " +
                "no later than `$OWN_TIMESTAMP`: ${versions[10]}; a microsecond earlier: ${versions[11]}.")
        }
    }

    // ---------------------------------------------------------------- a stream's state

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `both runtimes read the same state of a stream`(c: Config) {
        for (reads in c.reads) {
            val dotnet = reads.dotnet["state"]
            val jvm = c.jvmState(reads.stream)
            if (reads.stream == c.missingStream) {
                assertTrue(dotnet.isNull, "Marten's state of a stream nobody wrote: $dotnet")
                assertNull(jvm)
                continue
            }
            assertNotNull(jvm, "${c.shape}: the JVM's state of ${reads.stream}")
            if (c.keyed) {
                assertEquals(reads.stream, text(dotnet["key"]))
                assertEquals(reads.stream, jvm!!.key())
                assertNull(jvm.id())
            } else {
                assertEquals(reads.stream, text(dotnet["id"]))
                assertEquals(UUID.fromString(reads.stream), jvm!!.id())
                assertNull(jvm.key())
                assertNull(text(dotnet["key"]))
            }
            assertEquals(dotnet["version"].asLong(), jvm.version(), "${c.shape}, ${reads.stream}: the version")
            assertEquals(text(dotnet["aggregateType"]), jvm.aggregateType()?.simpleName, "${c.shape}, ${reads.stream}: the aggregate type")
            assertEquals(instant(dotnet["lastTimestamp"]), jvm.lastTimestamp(), "${c.shape}, ${reads.stream}: the last timestamp")
            assertEquals(instant(dotnet["created"]), jvm.created(), "${c.shape}, ${reads.stream}: created")
            assertEquals(dotnet["isArchived"].asBoolean(), jvm.isArchived, "${c.shape}, ${reads.stream}: archived")
            assertEquals(dotnet["compactedVersion"].asLong(), jvm.compactedVersion(), "${c.shape}, ${reads.stream}: the compacted version")
        }

        val trip = if (c.keyed) "InteropKeyedTrip" else "InteropTrip"
        for (reads in c.live()) {
            assertEquals(5L, reads.dotnet["state"]["version"].asLong())
            assertFalse(reads.dotnet["state"]["isArchived"].asBoolean())
            // a store that started no stream of the type finds the type among its projections, or not at all
            assertEquals(if (c.registered) trip else null, text(reads.dotnet["state"]["aggregateType"]), "${c.shape}: Marten's aggregate type of ${reads.stream}")
        }
        // the store that started a stream of the type knows its alias from then on, as a Marten store does
        assertEquals(trip, c.jvmState(c.jvmStream, c.writer)!!.aggregateType()?.simpleName)
        val archived = c.readsOf(c.archivedStream).dotnet["state"]
        assertTrue(archived["isArchived"].asBoolean(), "the state of an archived stream is read, and says so: $archived")
        assertEquals(2L, archived["version"].asLong())
        if (!c.keyed) {
            Results.line(file, "- `${c.shape}`: `FetchStreamStateAsync` and `fetchStreamState` give the same state for Marten's stream, the JVM's, " +
                "the archived one (`isArchived` true, version 2) and one nobody wrote (none); the aggregate type of a stream typed `interop_trip`, " +
                "from a store that started no such stream: ${text(c.readsOf(c.jvmStream).dotnet["state"]["aggregateType"])} on both.")
        }
    }

    // ---------------------------------------------------------------- the same reads in one batch, and by the stream plans

    /**
     * Marten runs every read of a stream again in ONE batch (the state through `FetchStreamStatePlan`, every second
     * bound through `FetchStreamPlan`, the others and the loads through `batch.Events`), and the JVM does the same
     * with its own batch and plans: four answers of each read, all the same.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `both runtimes read the same in a batch and by the stream plans`(c: Config) {
        for (reads in c.reads) {
            val alone = reads.dotnet
            val batched = alone["batched"]

            c.store.querySession().use { session ->
                val batch = session.createBatchQuery()
                val state = batch.queryByPlan(if (c.keyed) FetchStreamStatePlan(reads.stream) else FetchStreamStatePlan(UUID.fromString(reads.stream)))
                val bounded = reads.bounds.mapIndexed { i, bound ->
                    when {
                        c.keyed && i % 2 == 1 -> batch.queryByPlan(FetchStreamPlan(reads.stream, bound.version, bound.timestamp, bound.fromVersion))
                        c.keyed -> batch.events.fetchStream(reads.stream, bound.version, bound.timestamp, bound.fromVersion)
                        i % 2 == 1 -> batch.queryByPlan(FetchStreamPlan(UUID.fromString(reads.stream), bound.version, bound.timestamp, bound.fromVersion))
                        else -> batch.events.fetchStream(UUID.fromString(reads.stream), bound.version, bound.timestamp, bound.fromVersion)
                    }
                }
                val loaded = reads.load.map { batch.events.load(it) }
                batch.execute()
                assertEquals(1, session.requestCount, "${c.shape}: the JVM's batch is one request")

                // the state: Marten alone, Marten batched, the JVM batched (the JVM alone is the test above)
                val dotnetState = alone["state"]
                assertEquals(dotnetState, batched["state"], "${c.shape}, ${reads.stream}: Marten's state alone and in a batch")
                val jvmState = state.get()
                if (dotnetState.isNull) {
                    assertNull(jvmState)
                } else {
                    assertEquals(dotnetState["version"].asLong(), jvmState!!.version())
                    assertEquals(text(dotnetState["aggregateType"]), jvmState.aggregateType()?.simpleName)
                    assertEquals(instant(dotnetState["lastTimestamp"]), jvmState.lastTimestamp())
                    assertEquals(instant(dotnetState["created"]), jvmState.created())
                    assertEquals(dotnetState["isArchived"].asBoolean(), jvmState.isArchived)
                    assertEquals(c.jvmState(reads.stream), jvmState, "${c.shape}, ${reads.stream}: the JVM's state alone and in a batch")
                }

                // every bound
                val dotnetBatched = batched["bounded"].items()
                assertEquals(reads.bounds.size, dotnetBatched.size)
                reads.bounds.forEachIndexed { i, bound ->
                    val dotnetAlone = alone["bounded"].items()[i]["versions"].items().map { it.asLong() }
                    assertEquals(dotnetAlone, dotnetBatched[i].items().map { it.asLong() }, "${c.shape}, ${reads.stream}, $bound: Marten alone and in a batch")
                    assertEquals(dotnetAlone, bounded[i].get().map { it.version() }, "${c.shape}, ${reads.stream}, $bound: Marten's and the JVM's batch")
                }

                // every load
                val dotnetLoaded = batched["loaded"].items()
                assertEquals(reads.load.size, dotnetLoaded.size)
                reads.load.forEachIndexed { i, id ->
                    val jvm = loaded[i].get()
                    val dotnet = dotnetLoaded[i]
                    assertEquals(alone["loaded"].items()[i].isNull, dotnet.isNull, "${c.shape}, $id: Marten alone and in a batch")
                    if (dotnet.isNull) {
                        assertNull(jvm, "${c.shape}, $id")
                    } else {
                        assertEquals(UUID.fromString(dotnet["id"].asString()), jvm!!.id())
                        assertEquals(dotnet["version"].asLong(), jvm.version())
                        assertEquals(dotnet["eventTypeName"].asString(), jvm.eventTypeName())
                        assertEquals(dotnet["isArchived"].asBoolean(), jvm.isArchived)
                    }
                }
            }
        }

        // the archived stream in a batch: a state that says so, no events, and its events by their ids
        val archived = c.readsOf(c.archivedStream).dotnet["batched"]
        assertTrue(archived["state"]["isArchived"].asBoolean())
        assertTrue(archived["bounded"].items().all { it.size() == 0 })
        assertTrue(archived["loaded"].items().all { it["isArchived"].asBoolean() })
        if (!c.keyed) {
            Results.line(file, "- `${c.shape}`: each stream's state, fourteen bounds and loads by id, sent by Marten as one batch (the state through " +
                "`FetchStreamStatePlan`, every second bound through `FetchStreamPlan`) and by the JVM as one batch with its own plans, answer what " +
                "the single calls answer on both.")
        }
    }

    // ---------------------------------------------------------------- a query over the events of every stream

    /**
     * `QueryEventsAsync(EventQuery)` and `queryEvents(EventQuery)` over the same rows: the total, the page number
     * and size as reported, and the page's events by id, in order, for each of the queries. A filter on a metadata
     * column the store does not write is refused by both, by the filter's name.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `both runtimes answer the same queries over the events of every stream`(c: Config) {
        val metadataFilters = setOf("correlationId", "causationId", "userName")
        var answered = 0
        var refused = 0
        val totals = LinkedHashMap<String, Long>()

        c.queries.forEachIndexed { i, (label, query) ->
            val dotnet = c.queryAnswers[i]
            val what = "${c.shape}, $label"
            val jvm: Result<PagedEvents> = runCatching { c.store.querySession().use { it.events.queryEvents(query) } }

            if (label == "a negative page size") {
                // Marten sends it and the server refuses the page's LIMIT; the JVM refuses the call
                assertFalse(dotnet["ok"].asBoolean(), "$what: $dotnet")
                assertEquals("Marten.Exceptions.MartenCommandException", dotnet["error"].asString(), what)
                assertEquals("2201W", text(dotnet["sqlState"]), what)
                assertTrue(jvm.exceptionOrNull() is IllegalArgumentException, "$what: ${jvm.exceptionOrNull()}")
                return@forEachIndexed
            }

            val unsupported = !c.metadata && (query.correlationId() != null || query.causationId() != null || query.userName() != null)
            if (unsupported) {
                assertFalse(dotnet["ok"].asBoolean(), "$what: $dotnet")
                assertEquals("System.NotSupportedException", dotnet["error"].asString(), what)
                val failure = jvm.exceptionOrNull()
                assertTrue(failure is UnsupportedOperationException, "$what: $failure")
                // both name the same filters, each in its own runtime's spelling of the member
                for (member in metadataFilters) {
                    val named = dotnet["message"].asString().contains("EventQuery." + member.replaceFirstChar { it.uppercase() })
                    assertEquals(named, failure!!.message!!.contains("EventQuery.$member"), "$what: $member in ${failure.message} and in ${dotnet["message"]}")
                }
                refused++
                return@forEachIndexed
            }

            assertTrue(dotnet["ok"].asBoolean(), "$what: Marten's answer $dotnet")
            val page = jvm.getOrThrow()
            assertEquals(dotnet["total"].asLong(), page.totalCount(), "$what: the total")
            assertEquals(dotnet["pageNumber"].asInt(), page.pageNumber(), "$what: the page number")
            assertEquals(dotnet["pageSize"].asInt(), page.pageSize(), "$what: the page size")
            assertEquals(dotnet["ids"].items().map { it.asString() }, page.events().map { it.id().toString() }, "$what: the events of the page, in order")
            assertEquals(dotnet["sequences"].items().map { it.asLong() }, page.events().map { it.sequence() }, "$what: their sequences")
            assertEquals(dotnet["types"].items().map { it.asString() }, page.events().map { it.eventTypeName() }, "$what: their types")
            totals[label] = page.totalCount()
            answered++
        }

        // what Marten answers is what the queries mean: checked on totals both runtimes gave
        assertEquals(10L, totals["no filter"], "the archived stream's two events are left out")
        assertEquals(10L, totals["the second page of three"])
        assertEquals(10L, totals["a page past the end"])
        assertEquals(10L, totals["a page of no events"])
        assertEquals(6L, totals["one type"])
        assertEquals(4L, totals["two types"])
        assertEquals(8L, totals["a type and a list that repeats it and names an unknown one"])
        assertEquals(0L, totals["a type nobody has"])
        assertEquals(5L, totals["Marten's stream"])
        assertEquals(5L, totals["the JVM's stream"])
        assertEquals(0L, totals["the archived stream"])
        assertEquals(0L, totals["a stream nobody wrote"])
        // a Guid is the same Guid in any of its forms; a key is the text it is
        assertEquals(if (c.keyed) 0L else 5L, totals.entries.single { it.key.startsWith("Marten's stream in upper case") }.value)
        assertEquals(0L, totals["a text of the other identity"])
        assertEquals(5L, totals["a sequence window"])
        assertEquals(3L, totals["a sequence floor"])
        assertEquals(2L, totals["a sequence ceiling"])
        assertEquals(1L, totals["a sequence window of one event"])
        assertEquals(0L, totals["an inverted sequence window"])
        assertEquals(0L, totals["before every event"])
        assertEquals(10L, totals["the default tenant"])
        assertEquals(0L, totals["another tenant"])
        assertEquals(3L, totals["a stream and a type, the second page of one"])
        if (c.metadata) {
            assertEquals(10L, totals["a correlation id"])
            assertEquals(0L, totals["a correlation id nobody set"])
            assertEquals(10L, totals["a causation id"])
            assertEquals(10L, totals["a user name"])
            assertEquals(0L, totals["a user name in another case"])
            assertEquals(1L, totals["the three metadata values, a type and a stream"])
            assertEquals(0, refused)
        } else {
            assertEquals(6, refused, "the six queries that filter on a metadata column")
        }
        assertEquals(c.queries.size - 1 - refused, answered)

        if (!c.keyed) {
            Results.line(file, "- `${c.shape}`: $answered queries answer the same from `QueryEventsAsync` and `queryEvents` (the total, the page as reported, " +
                "the page's events by id in order)" + (if (refused > 0) ", and $refused that filter on a metadata column the store does not write are refused by both " +
                "(`System.NotSupportedException`, `UnsupportedOperationException`), naming the same filters" else "") +
                ". From the third event's time on: ${totals["from the third event's time"]} events; up to it: ${totals["to the third event's time"]}; " +
                "up to a microsecond before: ${totals["to a microsecond before the third event's time"]}; from `$OWN_TIMESTAMP` on: " +
                "${totals["from the time some events were given"]}; a microsecond later: ${totals["from a microsecond after it"]}. " +
                "A negative page size: Marten's `MartenCommandException` over 2201W after its count has run, the JVM's `IllegalArgumentException` at the call.")
        }
    }

    // ---------------------------------------------------------------- one event by its id

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `both runtimes load the same event by its id`(c: Config) {
        var compared = 0
        for (reads in c.reads) {
            val answers = reads.dotnet["loaded"].items()
            assertEquals(reads.load.size, answers.size)
            reads.load.forEachIndexed { i, id ->
                val dotnet = answers[i]
                val jvm = c.store.querySession().use { it.events.load(id) }
                if (dotnet.isNull) {
                    assertNull(jvm, "${c.shape}: Marten finds no event $id")
                    return@forEachIndexed
                }
                assertNotNull(jvm, "${c.shape}: Marten finds the event $id")
                val what = "${c.shape}, version ${jvm!!.version()} of ${reads.stream}"
                assertEquals(id, jvm.id())
                assertEquals(dotnet["version"].asLong(), jvm.version(), what)
                assertEquals(dotnet["sequence"].asLong(), jvm.sequence(), what)
                assertEquals(dotnet["eventTypeName"].asString(), jvm.eventTypeName(), what)
                assertEquals(dotnet["clrType"].asString(), jvm.data()!!.javaClass.simpleName, what)
                assertEquals(instant(dotnet["timestamp"]), jvm.timestamp(), what)
                assertEquals(dotnet["tenantId"].asString(), jvm.tenantId(), what)
                if (c.keyed) assertEquals(text(dotnet["streamKey"]), jvm.streamKey(), what) else assertEquals(text(dotnet["streamId"]), jvm.streamId().toString(), what)
                assertEquals(text(dotnet["correlationId"]), jvm.correlationId(), what)
                assertEquals(text(dotnet["causationId"]), jvm.causationId(), what)
                assertEquals(text(dotnet["userName"]), jvm.userName(), what)
                val dotnetHeaders = dotnet["headers"].let { if (it == null || it.isNull || it.size() == 0) emptyMap() else it.propertyNames().associateWith { name -> it[name].asString() } }
                assertEquals(dotnetHeaders, (jvm.headers() ?: emptyMap()).mapValues { it.value.toString() }, what)
                assertEquals(dotnet["isArchived"].asBoolean(), jvm.isArchived, what)
                when (val data = jvm.data()) {
                    is TripStarted -> assertEquals(listOf<Any>(dotnet["data"]["Rider"].asString(), dotnet["data"]["Seats"].asInt()), listOf<Any>(data.rider, data.seats), what)
                    is TripLeg -> assertEquals(dotnet["data"]["Kilometres"].asInt(), data.kilometres, what)
                    is TripEnded -> assertEquals(dotnet["data"]["Paid"].asBoolean(), data.paid, what)
                    else -> throw AssertionError("$what: an event of ${data?.javaClass}")
                }
                compared++
            }
        }
        // five of each live stream and two archived ones
        assertEquals(12, compared, c.shape)

        // the metadata each event carries, on Marten's answers, which the JVM's equal
        for (reads in c.live()) {
            for (event in reads.dotnet["loaded"].items().take(5)) {
                assertEquals(if (c.metadata) "corr-s" else null, text(event["correlationId"]), "${c.shape}: $event")
                assertEquals(if (c.metadata) "cause-s" else null, text(event["causationId"]), "${c.shape}: $event")
                assertEquals(if (c.metadata) "user-s" else null, text(event["userName"]), "${c.shape}: $event")
                assertFalse(event["isArchived"].asBoolean())
            }
            assertTrue(reads.dotnet["loaded"].items()[5].isNull, "an id that is not stored")
        }
        for (event in c.readsOf(c.archivedStream).dotnet["loaded"].items()) {
            assertTrue(event["isArchived"].asBoolean(), "an archived event is loaded by its id, and says so: $event")
        }
        if (!c.keyed) {
            Results.line(file, "- `${c.shape}`: `LoadAsync(Guid)` and `load(id)` give the same event for each of the twelve stored ones " +
                "(version, sequence, type, time, tenant, stream, the four metadata values, the archived flag, the data), two of them archived, and none for an id that is not stored.")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `both runtimes load an event as its type and refuse another type`(c: Config) {
        for (reads in c.live()) {
            val (leg, started, nobody) = reads.dotnet["legs"].items()
            val (legId, startedId, nobodyId) = reads.loadLegs

            assertEquals(2L, leg["version"].asLong())
            assertEquals(4, leg["kilometres"].asInt())
            val jvmLeg = c.store.querySession().use { it.events.load(TripLeg::class.java, legId) }!!
            assertEquals(2L, jvmLeg.version())
            assertEquals(4, jvmLeg.data().kilometres)

            // Marten's As<IEvent<T>>() and the JVM's twin of it
            assertEquals("System.InvalidCastException", text(started["error"]), "${c.shape}: Marten's LoadAsync<TripLeg> of a TripStarted: $started")
            assertThrows(ClassCastException::class.java) { c.store.querySession().use { it.events.load(TripLeg::class.java, startedId) } }

            assertTrue(nobody.isNull, "${c.shape}: $nobody")
            assertNull(c.store.querySession().use { it.events.load(TripLeg::class.java, nobodyId) })
        }
        val archivedLeg = c.readsOf(c.archivedStream).dotnet["legs"].items().single()
        assertEquals(9, archivedLeg["kilometres"].asInt())
        assertEquals(9, c.store.querySession().use { it.events.load(TripLeg::class.java, c.archivedIds[1]) }!!.data().kilometres)
        if (!c.keyed) {
            Results.line(file, "- `${c.shape}`: `LoadAsync<TripLeg>` and `load(TripLeg, id)` give the leg, refuse a `TripStarted` " +
                "(`System.InvalidCastException`, `ClassCastException`) and give none for an id that is not stored.")
        }
    }
}

/** An [EventQuery] as the console's `query` step reads it. */
internal fun eventQueryJson(query: EventQuery): String {
    val members = ArrayList<String>()
    fun text(name: String, value: Any?) { if (value != null) members.add("\"$name\":" + DotnetHarness.json.writeValueAsString(value.toString())) }
    text("eventTypeName", query.eventTypeName())
    if (query.eventTypeNames().isNotEmpty()) members.add("\"eventTypeNames\":" + DotnetHarness.json.writeValueAsString(query.eventTypeNames()))
    text("streamId", query.streamId())
    text("correlationId", query.correlationId())
    text("causationId", query.causationId())
    text("userName", query.userName())
    text("tenantId", query.tenantId())
    text("timestampFrom", query.timestampFrom())
    text("timestampTo", query.timestampTo())
    query.sequenceFloor()?.let { members.add("\"sequenceFloor\":$it") }
    query.sequenceCeiling()?.let { members.add("\"sequenceCeiling\":$it") }
    members.add("\"pageNumber\":${query.pageNumber()}")
    members.add("\"pageSize\":${query.pageSize()}")
    return "{" + members.joinToString(",") + "}"
}
