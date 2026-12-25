package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.Decider
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.NewEvent
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The first event slice both ways against released .NET Marten (#8), on one schema that .NET created, for Guid
 * stream ids and for string keys: a stream the JVM starts through `session.events` is read, aggregated live and
 * appended to by Marten, and the reverse; the rows either runtime writes to `mt_streams` and `mt_events` are compared
 * column by column; and both appending to one stream at once leave one gapless version sequence.
 *
 * These shapes have no snapshot: every aggregate is live. The inline snapshots and the fetches for writing, with the
 * optimistic conflict on whichever runtime loses, are checked where they are built.
 */
/** An event only the JVM has a class for: no .NET shape registers its alias. */
class TripRerouted(val via: String = "")

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventSliceInteropTests {
    private companion object {
        /** The end of every string stream key of these tests. */
        const val QUOTED_SUFFIX = "-o'k"
    }

    private val file = "event-slice-interop"

    /** One stream identity: its shape, the schema .NET created for it, the JVM store over that schema, and raw reads. */
    private inner class Side(val keyed: Boolean) {
        val shape = if (keyed) InteropShapes.EVENT_SLICE_LIVE_STRING else InteropShapes.EVENT_SLICE_LIVE
        val schema = InteropShapes.schemaFor(shape, "_both_ways")
        lateinit var store: DocumentStore
        lateinit var ds: HikariDataSource

        fun open() {
            DotnetHarness.run("create-schema", shape, schema)
            store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
            ds = dataSourceIn(schema)
        }

        fun close() {
            if (::store.isInitialized) store.close()
            if (::ds.isInitialized) ds.close()
        }

        /** A key holds a quote on purpose: a stream key is a value, and is only ever bound. */
        fun newStream(): String = if (keyed) "trip/" + UUID.randomUUID() + QUOTED_SUFFIX else UUID.randomUUID().toString()

        /** The stream's id as the driver binds it: a UUID, or the key. */
        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)

        fun dotnet(vararg steps: String): List<JsonNode> =
            DotnetHarness.run("event-calls", shape, schema, """{"steps":[${steps.joinToString(",")}]}""")["steps"].items()

        fun rows(sql: String, vararg values: Any): List<List<String?>> = ds.connection.use { c ->
            c.prepareStatement(sql).use { s ->
                values.forEachIndexed { i, v -> s.setObject(i + 1, v) }
                s.executeQuery().use { rs ->
                    val out = ArrayList<List<String?>>()
                    while (rs.next()) out += (1..rs.metaData.columnCount).map { rs.getString(it) }
                    out
                }
            }
        }

        // ---- the JVM's calls ----

        fun jvmStart(stream: String, aggregate: Class<*>?, vararg events: Any) = store.lightweightSession().use { session ->
            val operations = session.events
            when {
                keyed && aggregate != null -> operations.startStream(aggregate, stream, *events)
                keyed -> operations.startStream(stream, *events)
                aggregate != null -> operations.startStream(aggregate, UUID.fromString(stream), *events)
                else -> operations.startStream(UUID.fromString(stream), *events)
            }
            session.saveChanges()
        }

        fun jvmAppend(stream: String, vararg events: Any) = store.lightweightSession().use { session ->
            val action = if (keyed) session.events.append(stream, *events) else session.events.append(UUID.fromString(stream), *events)
            session.saveChanges()
            action.events().map { it.version() }
        }

        fun jvmEvents(stream: String) = store.querySession().use { session ->
            if (keyed) session.events.fetchStream(stream) else session.events.fetchStream(UUID.fromString(stream))
        }

        /** The live log as the JVM builds it: how many events it counted, the rider, and the id the store gave it. */
        fun jvmLog(stream: String): Triple<Int, String, String>? = store.querySession().use { session ->
            if (keyed) session.events.aggregateStream(InteropKeyedTripLog::class.java, stream)?.let { Triple(it.events, it.rider, it.id) }
            else session.events.aggregateStream(InteropTripLog::class.java, UUID.fromString(stream))?.let { Triple(it.events, it.rider, it.id.toString()) }
        }

        val logType: Class<*> get() = if (keyed) InteropKeyedTripLog::class.java else InteropTripLog::class.java

        /** Waits until [stream] is stored: the sign that the console holds its handle. */
        fun awaitStream(stream: String, console: java.util.concurrent.CompletableFuture<JsonNode>) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            while (rows("select 1 from mt_streams where id = ?", bound(stream)).isEmpty()) {
                check(!console.isDone) { "Marten's step ended before it gave its sign: ${console.get()}" }
                check(System.nanoTime() < deadline) { "Marten never started the stream that says it holds its handle" }
                Thread.sleep(50)
            }
        }
    }

    private val guid = Side(keyed = false)
    private val string = Side(keyed = true)
    private fun side(keyed: Boolean) = if (keyed) string else guid

    @BeforeAll
    fun createSchemas() {
        DotnetHarness.assumeAvailable()
        guid.open()
        string.open()
        Results.line(file, "# The first event slice both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
    }

    @AfterAll
    fun close() {
        guid.close()
        string.close()
    }

    private fun quoted(text: String): String = DotnetHarness.json.writeValueAsString(text)

    private fun assertOk(step: JsonNode, what: String) = assertTrue(step["ok"].asBoolean(), "$what: $step")

    private fun JsonNode.longs(name: String): List<Long> = get("events").items().map { it[name].asLong() }
    private fun JsonNode.texts(name: String): List<String> = get("events").items().map { it[name].asString() }

    // ------------------------------------------------------------ the JVM writes, .NET reads and goes on

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun a_stream_the_jvm_starts_is_read_aggregated_and_appended_to_by_dotnet(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, side.logType, TripStarted("ann", 3), TripLeg(5))

        val (read, append, after) = side.dotnet(
            """{"op":"read","stream":${quoted(stream)},"snapshots":[]}""",
            """{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":7},{"kind":"ended","paid":false}]}""",
            """{"op":"read","stream":${quoted(stream)},"snapshots":[]}""",
        )

        // Marten reads the stream the JVM started: its state, each event under its own .NET class, and the live fold
        assertOk(read, "Marten's read of the JVM's stream")
        assertEquals(2L, read["version"].asLong())
        assertEquals(listOf(1L, 2L), read.longs("version"))
        assertEquals(listOf("trip_started", "trip_leg"), read.texts("eventTypeName"))
        assertEquals(listOf("MartenInterop.TripStarted", "MartenInterop.TripLeg"), read.texts("clrType"))
        assertEquals(listOf("*DEFAULT*", "*DEFAULT*"), read.texts("tenantId"))
        val first = read["events"][0]["data"]
        assertEquals("ann", first["Rider"].asString())
        assertEquals(3, first["Seats"].asInt())
        assertEquals(5, read["events"][1]["data"]["Kilometres"].asInt())
        assertEquals(2, read["log"]["Events"].asInt())
        assertEquals("ann", read["log"]["Rider"].asString())

        // Marten appends to it, and the versions go on from the JVM's
        assertOk(append, "Marten's append to the JVM's stream")
        assertEquals(listOf(3L, 4L), append.longs("version"))
        assertEquals(4, after["log"]["Events"].asInt())

        // and the JVM reads what both wrote
        val events = side.jvmEvents(stream)
        assertEquals(listOf(1L, 2L, 3L, 4L), events.map { it.version() })
        assertEquals(listOf("trip_started", "trip_leg", "trip_leg", "trip_ended"), events.map { it.eventTypeName() })
        assertEquals(listOf(TripStarted("ann", 3), TripLeg(5), TripLeg(7), TripEnded(false)), events.map { it.data() })
        assertEquals(events.map { it.sequence() }.sorted(), events.map { it.sequence() })
        assertEquals(4, events.map { it.sequence() }.distinct().size)
        assertEquals(Triple(4, "ann", stream), side.jvmLog(stream))
    }

    /**
     * An event the command pipeline appends comes from a decider as an alias and a body, with no class, so its
     * `mt_dotnet_type` is NULL where `session.events` writes the Java class name for the same event. Marten reads
     * the stream all the same: it finds the event's class by the alias, and looks at the column only for an alias
     * it has not registered. (The pipeline takes Guid stream ids only.)
     */
    @Test
    fun an_event_the_command_pipeline_appends_has_no_type_name_and_is_read_and_aggregated_by_dotnet() {
        val side = side(false)
        val stream = side.newStream()
        side.jvmStart(stream, side.logType, TripStarted("ida", 2))

        val decider = object : Decider<UUID, Int> {
            override fun streamId(command: UUID): UUID = command
            override fun initial(): Int = 0
            override fun evolve(state: Int, type: String, json: String): Int = state + 1
            override fun decide(command: UUID, state: Int): List<NewEvent> =
                listOf(NewEvent("trip_leg", side.store.serializer.toJson(TripLeg(9))))
        }
        val result = CommandPipeline.builder(side.store).build().handle(decider, UUID.fromString(stream))
        assertEquals(2L, result.version)

        val typeNames = side.rows("select mt_dotnet_type, mt_dotnet_type is null from mt_events where stream_id = ? order by version", side.bound(stream))
        assertEquals(listOf(listOf(TripStarted::class.java.name, "f"), listOf(null, "t")), typeNames)
        // every other column of the pipeline's row is what session.events writes for the same event
        val twin = side.newStream()
        side.jvmStart(twin, side.logType, TripStarted("ida", 2))
        side.jvmAppend(twin, TripLeg(9))
        assertEquals(eventRows(side, twin), eventRows(side, stream))

        val (read, append, after) = side.dotnet(
            """{"op":"read","stream":${quoted(stream)},"snapshots":[]}""",
            """{"op":"append","stream":${quoted(stream)},"events":[{"kind":"ended","paid":true}]}""",
            """{"op":"read","stream":${quoted(stream)},"snapshots":[]}""",
        )
        assertOk(read, "Marten's read of a stream that holds an event with no type name")
        assertEquals(listOf(1L, 2L), read.longs("version"))
        assertEquals(listOf("trip_started", "trip_leg"), read.texts("eventTypeName"))
        assertEquals(listOf("MartenInterop.TripStarted", "MartenInterop.TripLeg"), read.texts("clrType"))
        assertEquals(9, read["events"][1]["data"]["Kilometres"].asInt())
        assertEquals(2, read["log"]["Events"].asInt())
        assertOk(append, "Marten's append behind the pipeline's event")
        assertEquals(listOf(3L), append.longs("version"))
        assertEquals(3, after["log"]["Events"].asInt())
        Results.line(file, "- an event the JVM's command pipeline appended (mt_dotnet_type NULL), read by Marten: ${DotnetHarness.json.writeValueAsString(read["events"][1])}")
    }

    // ------------------------------------------------------------ .NET writes, the JVM reads and goes on

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun a_stream_dotnet_starts_is_read_aggregated_and_appended_to_by_the_jvm(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        val start = side.dotnet(
            """{"op":"start","stream":${quoted(stream)},"aggregate":"log","events":[{"kind":"started","rider":"bob","seats":2},{"kind":"leg","km":4}]}""",
        ).single()
        assertOk(start, "Marten's start")

        // the JVM finds each event's class by its alias: the row names a .NET type
        val events = side.jvmEvents(stream)
        assertEquals(listOf(1L, 2L), events.map { it.version() })
        assertEquals(listOf(TripStarted("bob", 2), TripLeg(4)), events.map { it.data() })
        assertEquals(listOf("trip_started", "trip_leg"), events.map { it.eventTypeName() })
        assertEquals(start.longs("sequence"), events.map { it.sequence() })
        assertEquals(start.texts("id"), events.map { it.id().toString() })
        assertTrue(events.all { it.tenantId() == "*DEFAULT*" && !it.isArchived })
        assertEquals(Triple(2, "bob", stream), side.jvmLog(stream))

        // the JVM appends to it, and Marten reads what both wrote
        assertEquals(listOf(3L, 4L), side.jvmAppend(stream, TripLeg(6), TripEnded(true)))
        val read = side.dotnet("""{"op":"read","stream":${quoted(stream)},"snapshots":[]}""").single()
        assertOk(read, "Marten's read after the JVM's append")
        assertEquals(4L, read["version"].asLong())
        assertEquals(listOf(1L, 2L, 3L, 4L), read.longs("version"))
        assertEquals(listOf("MartenInterop.TripStarted", "MartenInterop.TripLeg", "MartenInterop.TripLeg", "MartenInterop.TripEnded"), read.texts("clrType"))
        assertEquals(6, read["events"][2]["data"]["Kilometres"].asInt())
        assertEquals(true, read["events"][3]["data"]["Paid"].asBoolean())
        assertEquals(4, read["log"]["Events"].asInt())
        assertEquals("bob", read["log"]["Rider"].asString())
    }

    // ------------------------------------------------------------ the rows, column by column

    /** Every column of the stream's row but its id and its two times, as the server prints the row. */
    private fun streamRow(side: Side, stream: String): String? =
        side.rows("select (to_jsonb(s) - 'id' - 'timestamp' - 'created')::text from mt_streams s where id = ?", side.bound(stream)).singleOrNull()?.get(0)

    /** Every column of the stream's events but what differs by nature: the ids, the sequence, the time and the runtime's type name. */
    private fun eventRows(side: Side, stream: String): List<String?> = side.rows(
        "select (to_jsonb(e) - 'seq_id' - 'id' - 'stream_id' - 'timestamp' - 'mt_dotnet_type')::text from mt_events e where stream_id = ? order by version",
        side.bound(stream),
    ).map { it[0] }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_rows_either_runtime_writes_are_the_same_column_by_column(keyed: Boolean) {
        val side = side(keyed)
        Results.line(file, "")
        Results.line(file, "## The rows of each runtime, ${if (keyed) "string keys" else "Guid ids"}")

        // a typed start, an untyped start and a plain append that starts a stream, each followed by an append
        for (kind in listOf("typed start", "untyped start", "append that starts the stream")) {
            val jvm = side.newStream()
            val dotnet = side.newStream()
            val firstEvents = """[{"kind":"started","rider":"cy","seats":4},{"kind":"leg","km":8}]"""
            when (kind) {
                "typed start" -> {
                    side.jvmStart(jvm, side.logType, TripStarted("cy", 4), TripLeg(8))
                    assertOk(side.dotnet("""{"op":"start","stream":${quoted(dotnet)},"aggregate":"log","events":$firstEvents}""").single(), kind)
                }
                "untyped start" -> {
                    side.jvmStart(jvm, null, TripStarted("cy", 4), TripLeg(8))
                    assertOk(side.dotnet("""{"op":"start","stream":${quoted(dotnet)},"aggregate":"none","events":$firstEvents}""").single(), kind)
                }
                else -> {
                    side.jvmAppend(jvm, TripStarted("cy", 4), TripLeg(8))
                    assertOk(side.dotnet("""{"op":"append","stream":${quoted(dotnet)},"events":$firstEvents}""").single(), kind)
                }
            }
            side.jvmAppend(jvm, TripEnded(true))
            assertOk(side.dotnet("""{"op":"append","stream":${quoted(dotnet)},"events":[{"kind":"ended","paid":true}]}""").single(), "$kind, then an append")

            val jvmStream = streamRow(side, jvm) ?: fail("$kind: the JVM's stream row is not there")
            Results.line(file, "- $kind, mt_streams, the JVM: $jvmStream")
            Results.line(file, "- $kind, mt_streams, Marten:  ${streamRow(side, dotnet)}")
            assertEquals(streamRow(side, dotnet), jvmStream, "$kind: mt_streams")
            val jvmEvents = eventRows(side, jvm)
            for (row in jvmEvents) Results.line(file, "- $kind, mt_events, the JVM: $row")
            assertEquals(3, jvmEvents.size)
            assertEquals(eventRows(side, dotnet), jvmEvents, "$kind: mt_events")

            // what differs by nature: the runtime's own type name, which neither reads an event by
            val typeNames = side.rows("select mt_dotnet_type from mt_events where stream_id = ? order by version", side.bound(jvm)).map { it[0] }
            assertEquals(listOf(TripStarted::class.java.name, TripLeg::class.java.name, TripEnded::class.java.name), typeNames)
            val dotnetNames = side.rows("select mt_dotnet_type from mt_events where stream_id = ? order by version", side.bound(dotnet)).map { it[0] }
            assertEquals(listOf("MartenInterop.TripStarted, MartenInterop", "MartenInterop.TripLeg, MartenInterop", "MartenInterop.TripEnded, MartenInterop"), dotnetNames)

            // and the times: the events of one save carry one time, to the microsecond, and the stream row has both of its own
            for (stream in listOf(jvm, dotnet)) {
                val times = side.rows("select timestamp::text from mt_events where stream_id = ? order by version", side.bound(stream)).map { it[0]!! }
                assertEquals(times[0], times[1], "$kind: the two events of the first save")
                assertNotEquals(times[1], times[2], "$kind: the event of the second save")
                val row = side.rows("select timestamp is not null, created is not null, timestamp >= created from mt_streams where id = ?", side.bound(stream)).single()
                assertEquals(listOf("t", "t", "t"), row.map { it }, "$kind: the stream row's times")
            }
        }
    }

    // ------------------------------------------------------------ both at once

    @Test
    fun both_runtimes_appending_to_one_stream_give_one_gapless_version_sequence() {
        val side = guid
        val stream = side.newStream()
        side.jvmStart(stream, side.logType, TripStarted("eve", 1))

        val dotnetAppends = 40
        val steps = (1..dotnetAppends).joinToString(",") { """{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":$it}]}""" }
        val console = DotnetHarness.start("event-calls", side.shape, side.schema, """{"steps":[$steps]}""")

        // the JVM appends, one session each, for as long as the console runs
        var jvmAppends = 0
        while ((!console.isDone || jvmAppends < 15) && jvmAppends < 2000) {
            side.jvmAppend(stream, TripLeg(1000 + jvmAppends))
            jvmAppends++
            Thread.sleep(3)
        }
        val answers = console.get(120, TimeUnit.SECONDS)["steps"].items()
        val refused = answers.filterNot { it["ok"].asBoolean() }
        val dotnetWritten = answers.size - refused.size
        Results.line(file, "")
        Results.line(file, "## Both appending to one stream")
        Results.line(file, "- the JVM appended $jvmAppends events, Marten $dotnetWritten of $dotnetAppends; refused on Marten's side: ${refused.map { it["error"].asString() }}")

        // every append of either runtime is in the stream, once, in one sequence with no gap
        assertEquals(emptyList<JsonNode>(), refused, "a plain append waits for the stream's row and is not refused")
        val rows = side.rows("select version, seq_id, mt_dotnet_type from mt_events where stream_id = ? order by version", side.bound(stream))
        val total = 1 + jvmAppends + dotnetWritten
        assertEquals((1L..total).toList(), rows.map { it[0]!!.toLong() })
        assertEquals(total.toString(), side.rows("select version from mt_streams where id = ?", side.bound(stream)).single()[0])
        val sequences = rows.map { it[1]!!.toLong() }
        assertEquals(sequences.sorted(), sequences, "the sequence follows the version within a stream")
        assertEquals(total, sequences.distinct().size)

        // and they really were interleaved: the JVM wrote before and after an event of Marten's
        val writers = rows.drop(1).map { if (it[2]!!.startsWith("MartenInterop.")) "dotnet" else "jvm" }
        assertTrue(writers.indexOf("dotnet") in 1 until writers.lastIndexOf("jvm"), "the appends were not interleaved: $writers")

        assertEquals(total, side.jvmEvents(stream).size)
        assertEquals(total, side.jvmLog(stream)!!.first)
        val read = side.dotnet("""{"op":"read","stream":${quoted(stream)},"snapshots":[]}""").single()
        assertEquals(total.toLong(), read["version"].asLong())
        assertEquals(total, read["log"]["Events"].asInt())
    }

    /**
     * Marten's tombstone stream: after a save with events that failed, Marten 10.7.0 leaves a stream row at version 0
     * with no type and no events, under an id of the process's own. The JVM writes no such row (the lead's answer on
     * the node), and reads past the ones a .NET process left.
     */
    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun the_row_a_failed_dotnet_save_leaves_does_not_trouble_the_jvm(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        val emptyRows = "select s.id::text, s.version, s.type, (select count(*) from mt_events e where e.stream_id = s.id) from mt_streams s where s.version = 0 order by s.created"
        val before = side.rows(emptyRows).map { it[0] }.toSet()

        val steps = side.dotnet(
            """{"op":"start","stream":${quoted(stream)},"aggregate":"log","events":[{"kind":"started","rider":"ann","seats":1}]}""",
            """{"op":"start","stream":${quoted(stream)},"aggregate":"log","events":[{"kind":"started","rider":"bob","seats":1}]}""",
        )
        assertOk(steps[0], "the start")
        assertEquals("JasperFx.Events.ExistingStreamIdCollisionException", steps[1]["error"].asString(), "a start of a stream that exists")

        // Marten writes the row off the failing save's path (marten#5688); the console waits for that write
        // before it disposes its store (`EventSliceMartenRowsTests` records what happens when nothing waits)
        val left = side.rows(emptyRows)
        Results.line(file, "")
        Results.line(file, "## What a failed save on Marten's side leaves, ${if (keyed) "string keys" else "Guid ids"}")
        for (row in left) Results.line(file, "- mt_streams: id ${row[0]}, version ${row[1]}, type ${row[2]}, events ${row[3]}${if (row[0] in before) " (there before this test)" else ""}")
        assertTrue(left.isNotEmpty(), "Marten left a stream row at version 0 after its refused start")
        if (!keyed) assertTrue(left.any { it[0] !in before }, "with Guid ids every process that had a failed save leaves a row of its own: $left")
        for (row in left) {
            assertNull(row[2], "the row has no type: $row")
            assertEquals("0", row[3], "the row has no events: $row")
            // the JVM reads such a stream as one with no events, and builds nothing from it
            assertEquals(0, side.jvmEvents(row[0]!!).size)
            assertNull(side.jvmLog(row[0]!!))
        }

        // the stream itself is as the first start left it, for both
        assertEquals(listOf(1L), side.jvmEvents(stream).map { it.version() })
        assertEquals(Triple(1, "ann", stream), side.jvmLog(stream))
        // and the JVM appends to it and leaves no row of its own behind when its own start of it is refused
        assertEquals(listOf(2L), side.jvmAppend(stream, TripLeg(3)))
        val rowsBefore = side.rows("select count(*) from mt_streams").single()[0]
        org.junit.jupiter.api.Assertions.assertThrows(net.jasperfx.events.ExistingStreamIdCollisionException::class.java) {
            side.jvmStart(stream, side.logType, TripStarted("cat", 2))
        }
        assertEquals(rowsBefore, side.rows("select count(*) from mt_streams").single()[0], "a refused start on the JVM leaves no stream row")
    }

    // ------------------------------------------------------------ taking turns, and the conflict on Marten's side

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun both_runtimes_appending_to_one_stream_alternately_give_one_gapless_version_sequence(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, side.logType, TripStarted("flo", 1))

        // a turn each, four times: every append sees the version the other left
        var expected = 1L
        for (turn in 1..4) {
            val theirs = side.dotnet("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":$turn}]}""").single()
            assertOk(theirs, "Marten's append in turn $turn")
            assertEquals(listOf(++expected), theirs.longs("version"))
            assertEquals(listOf(++expected), side.jvmAppend(stream, TripLeg(100 + turn)))
        }

        val rows = side.rows("select version, seq_id, mt_dotnet_type from mt_events where stream_id = ? order by seq_id", side.bound(stream))
        assertEquals((1L..9L).toList(), rows.map { it[0]!!.toLong() }, "one sequence of versions with no gap, in the order of the sequence")
        assertEquals("9", side.rows("select version from mt_streams where id = ?", side.bound(stream)).single()[0])
        val writers = rows.map { if (it[2]!!.startsWith("MartenInterop.")) "dotnet" else "jvm" }
        assertEquals(listOf("jvm", "dotnet", "jvm", "dotnet", "jvm", "dotnet", "jvm", "dotnet", "jvm"), writers)

        // and both read the nine
        assertEquals((1L..9L).toList(), side.jvmEvents(stream).map { it.version() })
        assertEquals(9, side.jvmLog(stream)!!.first)
        val read = side.dotnet("""{"op":"read","stream":${quoted(stream)},"snapshots":[]}""").single()
        assertEquals(9L, read["version"].asLong())
        assertEquals(9, read["log"]["Events"].asInt())
        Results.line(file, "")
        Results.line(file, "- ${if (keyed) "string keys" else "Guid ids"}: the two runtimes appending in turn, versions ${rows.map { it[0] }}, written by $writers")
    }

    /**
     * The version Marten expects is behind the stream because the JVM appended: Marten refuses at its fetch when it
     * is told the version, and at its save when the JVM's append came behind its handle. The JVM's own side of this,
     * a JVM append that names the version it expects, comes with `fetchForWriting`.
     */
    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun a_version_dotnet_expects_that_a_jvm_append_has_passed_is_refused_at_its_fetch_and_at_its_save(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        val sign = side.newStream()
        side.jvmStart(stream, side.logType, TripStarted("gil", 1), TripLeg(2))
        assertEquals(listOf(3L), side.jvmAppend(stream, TripLeg(3)))

        // at the fetch: Marten is told version 2, and the stream is at 3
        val atFetch = side.dotnet("""{"op":"fetch","stream":${quoted(stream)},"aggregate":"log","expected":2,"events":[{"kind":"leg","km":50}]}""").single()
        assertEquals(false, atFetch["ok"].asBoolean(), "$atFetch")
        assertEquals("JasperFx.ConcurrencyException", atFetch["error"].asString(), "$atFetch")
        assertTrue(atFetch["message"].asString().contains("Expected the existing version to be 2, but was 3"), "$atFetch")

        // at the save: Marten fetches at 3, says so, and holds its handle until the JVM has moved the stream to 4
        val console = DotnetHarness.start("event-calls", side.shape, side.schema,
            """{"steps":[{"op":"fetch","stream":${quoted(stream)},"aggregate":"log","fetched":${quoted(sign)},"waitForVersion":4,"events":[{"kind":"leg","km":60}]}]}""")
        side.awaitStream(sign, console)
        assertEquals(listOf(4L), side.jvmAppend(stream, TripLeg(4)))
        val atSave = console.get(180, TimeUnit.SECONDS)["steps"].items().single()
        assertEquals(false, atSave["ok"].asBoolean(), "Marten's save behind the JVM's append should have been refused: $atSave")
        assertEquals("JasperFx.Events.EventStreamUnexpectedMaxEventIdException", atSave["error"].asString(), "$atSave")

        Results.line(file, "")
        Results.line(file, "## A version Marten expects that a JVM append has passed, ${if (keyed) "string keys" else "Guid ids"}")
        Results.line(file, "- at the fetch: ${atFetch["error"].asString()}: ${atFetch["message"].asString()}")
        Results.line(file, "- at the save: ${atSave["error"].asString()} (SQLSTATE ${atSave["sqlState"]}): ${atSave["message"].asString()}")

        // nothing of either refused write is stored
        assertEquals((1L..4L).toList(), side.jvmEvents(stream).map { it.version() })
        assertEquals("4", side.rows("select version from mt_streams where id = ?", side.bound(stream)).single()[0])
    }

    // ------------------------------------------------------------ a type name the other runtime cannot resolve

    /**
     * `mt_dotnet_type` is the one stored value that differs by design: the JVM writes the Java class name. Both
     * runtimes find an event's class by its alias (`type`), so the column matters only for an alias the reader has
     * not registered, and there neither can resolve the other's name.
     */
    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_event_whose_alias_the_reader_has_not_registered_is_not_resolved_by_the_other_runtimes_type_name(keyed: Boolean) {
        val side = side(keyed)
        Results.line(file, "")
        Results.line(file, "## An event whose alias the reader has not registered, ${if (keyed) "string keys" else "Guid ids"}")

        // the JVM writes an event of a class .NET has nothing for
        val mine = side.newStream()
        side.jvmStart(mine, null, TripStarted("hue", 1), TripRerouted("the coast"))
        val stored = side.rows("select type, mt_dotnet_type from mt_events where stream_id = ? order by version", side.bound(mine))
        assertEquals(listOf("trip_rerouted", TripRerouted::class.java.name), stored[1])
        val theirRead = side.dotnet("""{"op":"read","stream":${quoted(mine)},"snapshots":[]}""").single()
        Results.line(file, "- the JVM wrote type=${stored[1][0]}, mt_dotnet_type=${stored[1][1]}; Marten's read of the stream: " +
            if (theirRead["ok"].asBoolean()) "ok, ${theirRead["events"].size()} events" else "${theirRead["error"].asString()}: ${theirRead["message"].asString()}")
        assertEquals(false, theirRead["ok"].asBoolean(), "Marten cannot build an event from a Java class name: $theirRead")

        // .NET writes an event of a type the JVM has no class for
        val theirs = side.newStream()
        assertOk(side.dotnet("""{"op":"start","stream":${quoted(theirs)},"aggregate":"none","events":[{"kind":"started","rider":"ivy"},{"kind":"refunded","km":3}]}""").single(),
            "Marten's start")
        val theirStored = side.rows("select type, mt_dotnet_type from mt_events where stream_id = ? order by version", side.bound(theirs))
        val refused = org.junit.jupiter.api.Assertions.assertThrows(net.jasperfx.events.UnknownEventTypeException::class.java) { side.jvmEvents(theirs) }
        Results.line(file, "- Marten wrote type=${theirStored[1][0]}, mt_dotnet_type=${theirStored[1][1]}; the JVM's read of the stream: ${refused.javaClass.name}: ${refused.message}")
        assertEquals("trip_refunded", theirStored[1][0])
    }

    @Test
    fun a_stream_neither_runtime_has_is_empty_for_both() {
        val stream = guid.newStream()
        assertEquals(0, guid.jvmEvents(stream).size)
        assertNull(guid.jvmLog(stream))
        val read = guid.dotnet("""{"op":"read","stream":${quoted(stream)},"snapshots":[]}""").single()
        assertOk(read, "Marten's read of a stream that is not stored")
        assertEquals(0, read["events"].size())
        assertTrue(read["log"] == null || read["log"].isNull, "$read")
    }
}
