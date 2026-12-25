package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.ConcurrencyException
import net.jasperfx.events.EventStream
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The fetches for writing both ways against released .NET Marten (#8), on one schema that .NET created, for Guid
 * stream ids and for string keys: a stream either runtime wrote is fetched for writing by the other, with the
 * aggregate the other kept inline or folded live; the two writing to one stream leave one gapless version sequence;
 * and the optimistic conflict is raised on whichever loses, at its save or at its fetch.
 *
 * Where the order of two writers matters, it is made, not hoped for: the runtime that must be second waits for a
 * sign of the first in the database (a stream the first starts once it holds its handle, or a backend waiting on
 * the lock the first holds).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventFetchInteropTests {
    private companion object {
        /** The end of every string stream key of these tests: a stream key is a value, and is only ever bound. */
        const val QUOTED_SUFFIX = "-o'k"
    }

    private val file = "event-fetch-interop"

    /** What the tests read of the trip aggregate, from either runtime. */
    private data class Trip(val rider: String, val legs: Int, val kilometres: Int, val ended: Boolean)

    private inner class Side(val keyed: Boolean) {
        val shape = if (keyed) InteropShapes.EVENT_SLICE_STRING else InteropShapes.EVENT_SLICE
        val schema = InteropShapes.schemaFor(shape, "_fetches")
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

        fun newStream(): String = if (keyed) "trip/" + UUID.randomUUID() + QUOTED_SUFFIX else UUID.randomUUID().toString()

        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)

        fun dotnet(vararg steps: String): List<JsonNode> =
            DotnetHarness.run("event-calls", shape, schema, """{"steps":[${steps.joinToString(",")}]}""")["steps"].items()

        /** The same on another thread, for a step that waits for the JVM. */
        fun dotnetBehind(step: String): CompletableFuture<JsonNode> = CompletableFuture.supplyAsync { dotnet(step).single() }

        fun jvmStart(stream: String, vararg events: Any) = store.lightweightSession().use { session ->
            if (keyed) session.events.startStream(InteropKeyedTrip::class.java, stream, *events)
            else session.events.startStream(InteropTrip::class.java, UUID.fromString(stream), *events)
            session.saveChanges()
        }

        fun jvmAppend(stream: String, vararg events: Any): Long = store.lightweightSession().use { session ->
            val action = if (keyed) session.events.append(stream, *events) else session.events.append(UUID.fromString(stream), *events)
            session.saveChanges()
            action.events().last().version()
        }

        /** The JVM's fetch of the trip, which both runtimes keep inline. */
        fun fetchTrip(session: DocumentSession, stream: String, expected: Long? = null, exclusive: Boolean = false): EventStream<*> {
            val events = session.events
            return if (keyed) when {
                exclusive -> events.fetchForExclusiveWriting(InteropKeyedTrip::class.java, stream)
                expected != null -> events.fetchForWriting(InteropKeyedTrip::class.java, stream, expected)
                else -> events.fetchForWriting(InteropKeyedTrip::class.java, stream)
            } else when {
                exclusive -> events.fetchForExclusiveWriting(InteropTrip::class.java, UUID.fromString(stream))
                expected != null -> events.fetchForWriting(InteropTrip::class.java, UUID.fromString(stream), expected)
                else -> events.fetchForWriting(InteropTrip::class.java, UUID.fromString(stream))
            }
        }

        /** The JVM's fetch of the log, which both runtimes fold live. */
        fun fetchLog(session: DocumentSession, stream: String): EventStream<*> =
            if (keyed) session.events.fetchForWriting(InteropKeyedTripLog::class.java, stream)
            else session.events.fetchForWriting(InteropTripLog::class.java, UUID.fromString(stream))

        /** `mt_streams.version` of one stream, or null when it is not stored. */
        fun streamVersion(stream: String): Long? = ds.connection.use { c ->
            c.prepareStatement("select version from mt_streams where id = ?").use { s ->
                s.setObject(1, bound(stream))
                s.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }
        }

        /** The versions of the stream's events, in the order of their sequence. */
        fun versions(stream: String): List<Long> = ds.connection.use { c ->
            c.prepareStatement("select version from mt_events where stream_id = ? order by seq_id").use { s ->
                s.setObject(1, bound(stream))
                s.executeQuery().use { rs ->
                    val out = ArrayList<Long>()
                    while (rs.next()) out.add(rs.getLong(1))
                    out
                }
            }
        }

        /** Waits until [stream] is stored: the sign that .NET holds its handle. */
        fun awaitStream(stream: String, behind: CompletableFuture<JsonNode>) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            while (streamVersion(stream) == null) {
                check(!behind.isDone) { "Marten's step ended before it gave its sign: ${behind.get()}" }
                check(System.nanoTime() < deadline) { "Marten never started the stream that says it holds its handle" }
                Thread.sleep(50)
            }
        }

        /** Waits until a backend of this database waits on a lock in a statement that names this schema. */
        fun awaitBlockedWriter(behind: CompletableFuture<JsonNode>) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            while (true) {
                val waiting = ds.connection.use { c ->
                    c.prepareStatement(
                        "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock' and position(? in query) > 0",
                    ).use { s ->
                        s.setString(1, schema)
                        s.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
                    }
                }
                if (waiting > 0) return
                check(!behind.isDone) { "Marten's step ended without waiting on the lock: ${behind.get()}" }
                check(System.nanoTime() < deadline) { "Marten's append never waited on the stream's row" }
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
        Results.line(file, "# Fetches for writing both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
    }

    @AfterAll
    fun close() {
        guid.close()
        string.close()
    }

    private fun quoted(text: String): String = DotnetHarness.json.writeValueAsString(text)

    private fun assertOk(step: JsonNode, what: String) = assertTrue(step["ok"].asBoolean(), "$what: $step")

    private fun tripOf(aggregate: Any?): Trip? = when (aggregate) {
        null -> null
        is InteropTrip -> Trip(aggregate.rider, aggregate.legs, aggregate.kilometres, aggregate.ended)
        is InteropKeyedTrip -> Trip(aggregate.rider, aggregate.legs, aggregate.kilometres, aggregate.ended)
        else -> error("Not a trip: $aggregate")
    }

    /** The trip Marten's handle carried, as the console reports it. */
    private fun dotnetTrip(step: JsonNode): Trip? {
        val aggregate = step["aggregate"]
        if (aggregate == null || aggregate.isNull) return null
        return Trip(aggregate["Rider"].asString(), aggregate["Legs"].asInt(), aggregate["Kilometres"].asInt(), aggregate["Ended"].asBoolean())
    }

    private fun label(keyed: Boolean) = if (keyed) "string keys" else "Guid ids"

    // ------------------------------------------------------------ each fetches what the other wrote

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun a_stream_one_runtime_wrote_is_fetched_for_writing_by_the_other(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("ann", 3), TripLeg(5))

        // Marten's handle carries the snapshot the JVM stored, at the stream's version
        val theirs = side.dotnet("""{"op":"fetch","stream":${quoted(stream)},"aggregate":"trip","events":[{"kind":"leg","km":7}]}""").single()
        assertOk(theirs, "Marten's fetch")
        assertEquals(2L, theirs["startingVersion"].asLong())
        assertEquals(3L, theirs["currentVersion"].asLong())
        assertEquals(Trip("ann", 1, 5, false), dotnetTrip(theirs))

        // and the JVM's carries the one Marten stored in the save of that handle
        side.store.lightweightSession().use { session ->
            val mine = side.fetchTrip(session, stream)
            assertEquals(3L, mine.startingVersion())
            assertEquals(Trip("ann", 2, 12, false), tripOf(mine.aggregate()))
            mine.appendOne(TripEnded(true))
            assertEquals(4L, mine.currentVersion())
            session.saveChanges()
        }

        // a version each expects of the other's write
        val expecting = side.dotnet("""{"op":"fetch","stream":${quoted(stream)},"aggregate":"trip","expected":4,"events":[]}""").single()
        assertOk(expecting, "Marten's fetch at version 4")
        assertEquals(Trip("ann", 2, 12, true), dotnetTrip(expecting))
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))
        Results.line(file, "- ${label(keyed)}: a stream the JVM started is fetched for writing by Marten with the JVM's inline snapshot, and the reverse; versions ${side.versions(stream)}")
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun a_stream_that_is_not_stored_is_fetched_by_both_as_a_new_one(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()

        // the JVM's handle starts the stream at its save
        side.store.lightweightSession().use { session ->
            val mine = side.fetchTrip(session, stream)
            assertEquals(0L, mine.startingVersion())
            assertNull(mine.aggregate())
            mine.appendMany(TripStarted("bea", 1), TripLeg(2))
            session.saveChanges()
        }
        val theirs = side.dotnet("""{"op":"fetch","stream":${quoted(stream)},"aggregate":"trip","events":[]}""").single()
        assertOk(theirs, "Marten's fetch")
        assertEquals(2L, theirs["startingVersion"].asLong())
        assertEquals(Trip("bea", 1, 2, false), dotnetTrip(theirs))

        // and Marten's does
        val other = side.newStream()
        val started = side.dotnet(
            """{"op":"fetch","stream":${quoted(other)},"aggregate":"trip","events":[{"kind":"started","rider":"cal","seats":2},{"kind":"leg","km":4}]}""",
        ).single()
        assertOk(started, "Marten's fetch of a new stream")
        assertEquals(0L, started["startingVersion"].asLong())
        assertNull(dotnetTrip(started))
        side.store.lightweightSession().use { session ->
            val mine = side.fetchTrip(session, other, expected = 2)
            assertEquals(Trip("cal", 1, 4, false), tripOf(mine.aggregate()))
        }
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun a_live_aggregate_is_fetched_for_writing_from_the_events_of_both(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("dot", 3), TripLeg(5))

        val theirs = side.dotnet("""{"op":"fetch","stream":${quoted(stream)},"aggregate":"log","events":[{"kind":"leg","km":1}]}""").single()
        assertOk(theirs, "Marten's live fetch")
        assertEquals(2L, theirs["startingVersion"].asLong())
        assertEquals(2, theirs["aggregate"]["Events"].asInt())
        assertEquals("dot", theirs["aggregate"]["Rider"].asString())

        side.store.lightweightSession().use { session ->
            val mine = side.fetchLog(session, stream)
            assertEquals(3L, mine.startingVersion())
            val (events, rider) = when (val log = mine.aggregate()) {
                is InteropTripLog -> log.events to log.rider
                is InteropKeyedTripLog -> log.events to log.rider
                else -> error("Not a log: $log")
            }
            assertEquals(3, events)
            assertEquals("dot", rider)
            mine.appendOne(TripLeg(2))
            session.saveChanges()
        }
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))
    }

    // ------------------------------------------------------------ the conflict, on whichever loses

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun the_jvm_loses_at_its_save_when_dotnet_appends_behind_its_handle(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("eve", 3), TripLeg(5))

        side.store.lightweightSession().use { session ->
            val mine = side.fetchTrip(session, stream)
            assertEquals(2L, mine.startingVersion())
            assertOk(side.dotnet("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":100}]}""").single(), "Marten's append")

            mine.appendOne(TripLeg(1))
            val refused = assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
            Results.line(file, "- ${label(keyed)}: the JVM's save behind Marten's append is refused: ${refused.javaClass.name}")
        }

        // nothing of the refused save is stored: one gapless sequence, and the snapshot Marten wrote
        assertEquals(listOf(1L, 2L, 3L), side.versions(stream))
        assertEquals(3L, side.streamVersion(stream))
        side.store.lightweightSession().use { session ->
            assertEquals(Trip("eve", 2, 105, false), tripOf(side.fetchTrip(session, stream, expected = 3).aggregate()))
        }
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun dotnet_loses_at_its_save_when_the_jvm_appends_behind_its_handle(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        val sign = side.newStream()
        side.jvmStart(stream, TripStarted("fay", 3), TripLeg(5))

        // Marten fetches, says so, and holds its handle until the stream is at version 3
        val behind = side.dotnetBehind(
            """{"op":"fetch","stream":${quoted(stream)},"aggregate":"trip","fetched":${quoted(sign)},"waitForVersion":3,"events":[{"kind":"leg","km":100}]}""",
        )
        side.awaitStream(sign, behind)
        assertEquals(3L, side.jvmAppend(stream, TripLeg(9)))

        val theirs = behind.get(180, TimeUnit.SECONDS)
        assertFalse(theirs["ok"].asBoolean(), "Marten's save behind the JVM's append should have been refused: $theirs")
        assertTrue(theirs["error"].asString().endsWith("EventStreamUnexpectedMaxEventIdException"), theirs.toString())
        Results.line(file, "- ${label(keyed)}: Marten's save behind the JVM's append is refused: ${theirs["error"].asString()}")

        assertEquals(listOf(1L, 2L, 3L), side.versions(stream))
        side.store.lightweightSession().use { session ->
            assertEquals(Trip("fay", 2, 14, false), tripOf(side.fetchTrip(session, stream, expected = 3).aggregate()))
        }
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun a_version_the_other_runtime_has_moved_past_is_refused_at_the_fetch_by_both(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("gus", 3), TripLeg(5))
        assertOk(side.dotnet("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":1}]}""").single(), "Marten's append")

        val mine = side.store.lightweightSession().use { session ->
            assertThrows(ConcurrencyException::class.java) { side.fetchTrip(session, stream, expected = 2) }
        }
        assertEquals("Expected the existing version to be 2, but was 3", mine.message)

        val theirs = side.dotnet("""{"op":"fetch","stream":${quoted(stream)},"aggregate":"trip","expected":2,"events":[]}""").single()
        assertFalse(theirs["ok"].asBoolean(), theirs.toString())
        assertTrue(theirs["error"].asString().endsWith("ConcurrencyException"), theirs.toString())
        assertTrue(theirs["message"].asString().contains("Expected the existing version to be 2, but was 3"), theirs.toString())
        Results.line(file, "- ${label(keyed)}: an expected version behind the stream, the JVM: ${mine.javaClass.name}: ${mine.message}")
        Results.line(file, "- ${label(keyed)}: an expected version behind the stream, Marten: ${theirs["error"].asString()}: ${theirs["message"].asString()}")
    }

    // ------------------------------------------------------------ the exclusive fetch

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_exclusive_fetch_by_the_jvm_makes_dotnets_append_wait_for_its_save(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("hal", 3), TripLeg(5))

        val behind = side.store.lightweightSession().use { session ->
            val mine = side.fetchTrip(session, stream, exclusive = true)
            assertEquals(2L, mine.startingVersion())
            val append = side.dotnetBehind("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":100}]}""")
            side.awaitBlockedWriter(append)
            mine.appendOne(TripLeg(1))
            session.saveChanges()
            append
        }

        // Marten's append waited for the row: it comes after the JVM's event, and neither is refused
        val theirs = behind.get(180, TimeUnit.SECONDS)
        assertOk(theirs, "Marten's append behind the JVM's exclusive fetch")
        assertEquals(4L, theirs["events"].items().single()["version"].asLong())
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_exclusive_fetch_by_dotnet_makes_the_jvms_append_wait_for_its_save(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        val sign = side.newStream()
        side.jvmStart(stream, TripStarted("ida", 3), TripLeg(5))

        // Marten locks the row, says so, holds it a while, appends and saves
        val behind = side.dotnetBehind(
            """{"op":"fetch","stream":${quoted(stream)},"aggregate":"trip","exclusive":true,"fetched":${quoted(sign)},"holdMs":1500,"events":[{"kind":"leg","km":100}]}""",
        )
        side.awaitStream(sign, behind)

        // had the JVM's append not waited it would be version 3, and Marten's save would be refused
        assertEquals(4L, side.jvmAppend(stream, TripLeg(1)))
        val theirs = behind.get(180, TimeUnit.SECONDS)
        assertOk(theirs, "Marten's exclusive fetch and save")
        assertEquals(3L, theirs["currentVersion"].asLong())
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))
        Results.line(file, "- ${label(keyed)}: an exclusive fetch by either runtime makes the other's append wait for its save; versions ${side.versions(stream)}")
    }
}
