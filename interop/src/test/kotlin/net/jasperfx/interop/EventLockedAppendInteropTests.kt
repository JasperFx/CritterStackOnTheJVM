package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ArchivedStreamException
import net.jasperfx.events.NonExistentStreamException
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamLockedException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionOptions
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
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The appends that name a version or a lock, both ways against released .NET Marten (#43), on one schema that .NET
 * created, for Guid stream ids and for string keys: Marten's `Append(stream, expectedVersion, …)`,
 * `AppendOptimistic` and `AppendExclusive` against the JVM's `appendExpectingVersion`, `appendOptimistic` and
 * `appendExclusive`. Each runtime's append is checked against the other's writer: the optimistic conflict is raised
 * on whichever loses, an exclusive append by either makes the other's append wait for its save, and an exclusive
 * append against the other's lock is refused as a locked stream by both.
 *
 * Where the order of two writers matters, it is made, not hoped for: the runtime that must be second waits for a
 * sign of the first in the database (a stream the first starts once its call has returned, or a backend waiting on
 * the lock the first holds).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventLockedAppendInteropTests {
    private companion object {
        /** The end of every string stream key of these tests: a stream key is a value, and is only ever bound. */
        const val QUOTED_SUFFIX = "-o'k"
    }

    private val file = "event-locked-append-interop"

    private inner class Side(val keyed: Boolean) {
        val shape = if (keyed) InteropShapes.EVENT_SLICE_STRING else InteropShapes.EVENT_SLICE
        val schema = InteropShapes.schemaFor(shape, "_locked_appends")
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

        fun expecting(session: DocumentSession, stream: String, expected: Long, vararg events: Any): StreamAction =
            if (keyed) session.events.appendExpectingVersion(stream, expected, *events)
            else session.events.appendExpectingVersion(UUID.fromString(stream), expected, *events)

        fun optimistic(session: DocumentSession, stream: String, vararg events: Any): StreamAction =
            if (keyed) session.events.appendOptimistic(stream, *events) else session.events.appendOptimistic(UUID.fromString(stream), *events)

        fun exclusive(session: DocumentSession, stream: String, vararg events: Any): StreamAction =
            if (keyed) session.events.appendExclusive(stream, *events) else session.events.appendExclusive(UUID.fromString(stream), *events)

        /** `mt_streams.version` of one stream, or null when it is not stored. */
        fun streamVersion(stream: String): Long? = ds.connection.use { c ->
            c.prepareStatement("select version from mt_streams where id = ?").use { s ->
                s.setObject(1, bound(stream))
                s.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }
        }

        /** `is_archived` of the stream's row, then of each of its events in the order of their sequence. */
        fun archivedFlags(stream: String): List<Boolean> = ds.connection.use { c ->
            c.prepareStatement(
                "select is_archived from (select is_archived, 0 as seq from mt_streams where id = ? " +
                    "union all select is_archived, seq_id from mt_events where stream_id = ?) x order by seq",
            ).use { s ->
                s.setObject(1, bound(stream))
                s.setObject(2, bound(stream))
                s.executeQuery().use { rs ->
                    val out = ArrayList<Boolean>()
                    while (rs.next()) out.add(rs.getBoolean(1))
                    out
                }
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

        /** Waits until [stream] is stored: the sign that .NET's call has returned. */
        fun awaitStream(stream: String, behind: CompletableFuture<JsonNode>) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            while (streamVersion(stream) == null) {
                check(!behind.isDone) { "Marten's step ended before it gave its sign: ${behind.get()}" }
                check(System.nanoTime() < deadline) { "Marten never started the stream that says its call has returned" }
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
        Results.line(file, "# Appends that name a version or a lock, both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
    }

    @AfterAll
    fun close() {
        guid.close()
        string.close()
    }

    private fun quoted(text: String): String = DotnetHarness.json.writeValueAsString(text)

    private fun assertOk(step: JsonNode, what: String) = assertTrue(step["ok"].asBoolean(), "$what: $step")

    private fun assertRefused(step: JsonNode, exception: String, what: String) {
        assertFalse(step["ok"].asBoolean(), "$what should have been refused: $step")
        assertTrue(step["error"].asString().endsWith(exception), "$what: $step")
    }

    private fun label(keyed: Boolean) = if (keyed) "string keys" else "Guid ids"

    private fun oneSecond(): SessionOptions = SessionOptions.builder().timeout(Duration.ofSeconds(1)).build()

    // ------------------------------------------------------------ an expected version

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_append_that_names_the_version_is_checked_against_what_the_other_runtime_wrote(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("ann", 3), TripLeg(5))

        // Marten names the version the stream is at after its append, over the JVM's two events
        val theirs = side.dotnet("""{"op":"append","mode":"expecting","expected":3,"stream":${quoted(stream)},"events":[{"kind":"leg","km":7}]}""").single()
        assertOk(theirs, "Marten's append expecting version 3")
        assertEquals(2L, theirs["expectedVersionOnServer"].asLong())

        // and the JVM the same over Marten's event
        side.store.lightweightSession().use { session ->
            assertEquals(3L, side.expecting(session, stream, 4, TripLeg(9)).expectedVersionOnServer())
            session.saveChanges()
        }
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))

        // a version the stream is not at is refused by both, and nothing is written
        assertRefused(
            side.dotnet("""{"op":"append","mode":"expecting","expected":4,"stream":${quoted(stream)},"events":[{"kind":"leg","km":1}]}""").single(),
            "EventStreamUnexpectedMaxEventIdException", "Marten's append expecting version 4 of a stream at 4",
        )
        side.store.lightweightSession().use { session ->
            side.expecting(session, stream, 4, TripLeg(1))
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        }
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))
        Results.line(file, "- ${label(keyed)}: an append that names the version is checked by both against the other's events; versions ${side.versions(stream)}")
    }

    // ------------------------------------------------------------ the optimistic append, on whichever loses

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun the_jvms_optimistic_append_loses_at_its_save_when_dotnet_appends_behind_it(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("eve", 3), TripLeg(5))

        side.store.lightweightSession().use { session ->
            assertEquals(2L, side.optimistic(session, stream, TripLeg(1)).expectedVersionOnServer())
            assertOk(side.dotnet("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":100}]}""").single(), "Marten's append")

            val refused = assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
            Results.line(file, "- ${label(keyed)}: the JVM's optimistic append behind Marten's append is refused: ${refused.javaClass.name}")
        }

        assertEquals(listOf(1L, 2L, 3L), side.versions(stream))
        assertEquals(3L, side.streamVersion(stream))
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun dotnets_optimistic_append_loses_at_its_save_when_the_jvm_appends_behind_it(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        val sign = side.newStream()
        side.jvmStart(stream, TripStarted("fay", 3), TripLeg(5))

        // Marten reads the version, says so, and holds its session until the stream is at version 3
        val behind = side.dotnetBehind(
            """{"op":"append","mode":"optimistic","stream":${quoted(stream)},"fetched":${quoted(sign)},"waitForVersion":3,"events":[{"kind":"leg","km":100}]}""",
        )
        side.awaitStream(sign, behind)
        assertEquals(3L, side.jvmAppend(stream, TripLeg(9)))

        val theirs = behind.get(180, TimeUnit.SECONDS)
        assertRefused(theirs, "EventStreamUnexpectedMaxEventIdException", "Marten's optimistic append behind the JVM's append")
        Results.line(file, "- ${label(keyed)}: Marten's optimistic append behind the JVM's append is refused: ${theirs["error"].asString()}")

        assertEquals(listOf(1L, 2L, 3L), side.versions(stream))
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_optimistic_append_by_either_runtime_over_the_others_events_is_stored(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("gus", 3), TripLeg(5))

        val theirs = side.dotnet("""{"op":"append","mode":"optimistic","stream":${quoted(stream)},"events":[{"kind":"leg","km":7}]}""").single()
        assertOk(theirs, "Marten's optimistic append")
        assertEquals(2L, theirs["expectedVersionOnServer"].asLong())

        side.store.lightweightSession().use { session ->
            assertEquals(3L, side.optimistic(session, stream, TripLeg(9)).expectedVersionOnServer())
            session.saveChanges()
        }
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))
    }

    // ------------------------------------------------------------ the exclusive append

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_exclusive_append_by_the_jvm_makes_dotnets_append_wait_for_its_save(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("hal", 3), TripLeg(5))

        val behind = side.store.lightweightSession().use { session ->
            assertEquals(2L, side.exclusive(session, stream, TripLeg(1)).expectedVersionOnServer())
            val append = side.dotnetBehind("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":100}]}""")
            side.awaitBlockedWriter(append)
            session.saveChanges()
            append
        }

        // Marten's append waited for the row: it comes after the JVM's event, and neither is refused
        val theirs = behind.get(180, TimeUnit.SECONDS)
        assertOk(theirs, "Marten's append behind the JVM's exclusive append")
        assertEquals(4L, theirs["events"].items().single()["version"].asLong())
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_exclusive_append_by_dotnet_makes_the_jvms_append_wait_for_its_save(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        val sign = side.newStream()
        side.jvmStart(stream, TripStarted("ida", 3), TripLeg(5))

        // Marten locks the row, says so, holds it a while and saves
        val behind = side.dotnetBehind(
            """{"op":"append","mode":"exclusive","stream":${quoted(stream)},"fetched":${quoted(sign)},"holdMs":1500,"events":[{"kind":"leg","km":100}]}""",
        )
        side.awaitStream(sign, behind)

        // had the JVM's append not waited it would be version 3, and Marten's save would be refused
        assertEquals(4L, side.jvmAppend(stream, TripLeg(1)))
        val theirs = behind.get(180, TimeUnit.SECONDS)
        assertOk(theirs, "Marten's exclusive append and save")
        assertEquals(3L, theirs["events"].items().single()["version"].asLong())
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(stream))
        Results.line(file, "- ${label(keyed)}: an exclusive append by either runtime makes the other's append wait for its save; versions ${side.versions(stream)}")
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_exclusive_append_against_the_jvms_lock_is_refused_by_dotnet_as_a_locked_stream(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("jan", 3), TripLeg(5))

        side.store.lightweightSession().use { session ->
            side.exclusive(session, stream, TripLeg(1))

            val theirs = side.dotnet("""{"op":"append","mode":"exclusive","timeout":1,"stream":${quoted(stream)},"events":[{"kind":"leg","km":100}]}""").single()
            assertRefused(theirs, "StreamLockedException", "Marten's exclusive append against the JVM's lock")
            Results.line(file, "- ${label(keyed)}: Marten's exclusive append against the JVM's lock is refused: ${theirs["error"].asString()}")

            session.saveChanges()
        }
        assertEquals(listOf(1L, 2L, 3L), side.versions(stream))
    }

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_exclusive_append_against_dotnets_lock_is_refused_by_the_jvm_as_a_locked_stream(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        val sign = side.newStream()
        side.jvmStart(stream, TripStarted("kim", 3), TripLeg(5))

        val behind = side.dotnetBehind(
            """{"op":"append","mode":"exclusive","stream":${quoted(stream)},"fetched":${quoted(sign)},"holdMs":4000,"events":[{"kind":"leg","km":100}]}""",
        )
        side.awaitStream(sign, behind)

        side.store.lightweightSession(oneSecond()).use { session ->
            val refused = assertThrows(StreamLockedException::class.java) { side.exclusive(session, stream, TripLeg(1)) }
            assertTrue(session.pendingChanges.streams().isEmpty())
            Results.line(file, "- ${label(keyed)}: the JVM's exclusive append against Marten's lock is refused: ${refused.javaClass.name}")
        }

        assertOk(behind.get(180, TimeUnit.SECONDS), "Marten's exclusive append and save")
        assertEquals(listOf(1L, 2L, 3L), side.versions(stream))
    }

    // ------------------------------------------------------------ a stream that is not stored

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_optimistic_or_exclusive_append_to_a_stream_that_is_not_stored_is_refused_by_both(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()

        for (mode in listOf("optimistic", "exclusive")) {
            val theirs = side.dotnet("""{"op":"append","mode":"$mode","stream":${quoted(stream)},"events":[{"kind":"leg","km":1}]}""").single()
            assertRefused(theirs, "NonExistentStreamException", "Marten's $mode append to a stream that is not stored")
        }
        side.store.lightweightSession().use { session ->
            assertThrows(NonExistentStreamException::class.java) { side.optimistic(session, stream, TripLeg(1)) }
            assertThrows(NonExistentStreamException::class.java) { side.exclusive(session, stream, TripLeg(1)) }
        }
        assertNull(side.streamVersion(stream))
        Results.line(file, "- ${label(keyed)}: an optimistic or exclusive append to a stream that is not stored is refused by both as a non-existent stream")
    }

    // ------------------------------------------------------------ an archived stream

    /**
     * The append function refuses an archived stream (`MT001`), and each runtime raises its
     * `ArchivedStreamException` for it. The JVM archives nothing yet, so Marten does.
     */
    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_append_to_a_stream_dotnet_archived_is_refused_by_the_jvm_and_writes_nothing(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("ann", 3), TripLeg(5))
        assertOk(side.dotnet("""{"op":"archive","stream":${quoted(stream)}}""").single(), "Marten's ArchiveStream")
        assertEquals(listOf(true, true, true), side.archivedFlags(stream), "the stream's row and its two events are archived")

        side.store.lightweightSession().use { session ->
            if (keyed) session.events.append(stream, TripLeg(7)) else session.events.append(UUID.fromString(stream), TripLeg(7))
            val refused = assertThrows(ArchivedStreamException::class.java) { session.saveChanges() }
            assertEquals(side.bound(stream), refused.id())
        }
        side.store.lightweightSession().use { session ->
            side.expecting(session, stream, 3, TripLeg(7))
            assertThrows(ArchivedStreamException::class.java) { session.saveChanges() }
        }
        assertEquals(2L, side.streamVersion(stream))
        assertEquals(listOf(1L, 2L), side.versions(stream))

        // and Marten's own append is refused the same way
        val theirs = side.dotnet("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":9}]}""").single()
        assertRefused(theirs, "ArchivedStreamException", "Marten's append to the stream it archived")
        assertEquals(listOf(1L, 2L), side.versions(stream))
        Results.line(file, "- ${label(keyed)}: a stream Marten archived refuses the JVM's append and its append that names a version " +
            "(ArchivedStreamException, nothing written), and Marten's own append: ${theirs["error"].asString()}")
    }

    /**
     * **A recording of Marten 10.7.0, which the JVM does not follow** (the lead's call on #43). JasperFx's
     * `expectedStartingVersion` refuses an expected version below the event count once the events are on the
     * session's action, so the refused call's events stay there with no expected version and the next
     * `SaveChangesAsync` stores them unchecked. The JVM checks first and stores nothing of the refused call.
     * Filed upstream as JasperFx/jasperfx#1519. When this test fails on Marten's side, that issue has changed the
     * behaviour: drop the difference from the docs.
     */
    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_expected_version_below_the_event_count_is_refused_by_both_and_only_marten_then_saves_the_events(keyed: Boolean) {
        val side = side(keyed)
        fun refusedThenSave(stream: String, rest: String): JsonNode {
            val step = side.dotnet("""{"op":"append-refused-then-save","stream":${quoted(stream)},$rest}""").single()
            assertOk(step, "Marten's refused append and the save after it")
            assertEquals("System.ArgumentOutOfRangeException", step["callError"].asString(), "$step")
            assertTrue(step["callMessage"].asString().startsWith("The expected version cannot be less than the number of events being appended"), "$step")
            return step
        }
        fun jvmRefusedThenSave(stream: String, expected: Long, first: Any?, vararg events: Any): Int =
            side.store.lightweightSession().use { session ->
                if (first != null) {
                    if (keyed) session.events.append(stream, first) else session.events.append(UUID.fromString(stream), first)
                }
                val refused = assertThrows(IllegalArgumentException::class.java) { side.expecting(session, stream, expected, *events) }
                assertEquals("The expected version cannot be less than the number of events being appended", refused.message)
                val held = session.pendingChanges.streams().sumOf { it.events().size }
                session.saveChanges()
                held
            }
        val twoLegs = """"events":[{"kind":"leg","km":3},{"kind":"leg","km":4}]"""

        // a stored stream at version 2, and an append of two events that names version 1
        val theirs = side.newStream()
        side.jvmStart(theirs, TripStarted("ann", 3), TripLeg(5))
        var step = refusedThenSave(theirs, """"expected":1,$twoLegs""")
        assertEquals(2, step["pending"].single()["events"].asInt(), "Marten's session holds the refused call's events: $step")
        assertTrue(step["pending"].single()["expectedVersionOnServer"].isNull, "with no expected version: $step")
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(theirs), "and Marten's next save stored them")

        val ours = side.newStream()
        side.jvmStart(ours, TripStarted("ann", 3), TripLeg(5))
        assertEquals(0, jvmRefusedThenSave(ours, 1, null, TripLeg(3), TripLeg(4)), "the JVM's session holds nothing of the refused call")
        assertEquals(listOf(1L, 2L), side.versions(ours))

        // an earlier plain append in the same session, then an append of one event that names version 1
        val theirsAfterAnAppend = side.newStream()
        side.jvmStart(theirsAfterAnAppend, TripStarted("ann", 3), TripLeg(5))
        step = refusedThenSave(theirsAfterAnAppend, """"first":3,"expected":1,"events":[{"kind":"leg","km":4}]""")
        assertEquals(2, step["pending"].single()["events"].asInt(), "$step")
        assertEquals(listOf(1L, 2L, 3L, 4L), side.versions(theirsAfterAnAppend))

        val oursAfterAnAppend = side.newStream()
        side.jvmStart(oursAfterAnAppend, TripStarted("ann", 3), TripLeg(5))
        assertEquals(1, jvmRefusedThenSave(oursAfterAnAppend, 1, TripLeg(3), TripLeg(4)), "the earlier plain append stays pending")
        assertEquals(listOf(1L, 2L, 3L), side.versions(oursAfterAnAppend), "and is saved without the refused event")

        // a stream that is not stored
        val theirsMissing = side.newStream()
        step = refusedThenSave(theirsMissing, """"expected":1,"events":[{"kind":"started"},{"kind":"leg","km":4}]""")
        assertEquals(listOf(1L, 2L), side.versions(theirsMissing), "Marten's save started the stream with the refused events")

        val oursMissing = side.newStream()
        assertEquals(0, jvmRefusedThenSave(oursMissing, 1, null, TripStarted("ann", 3), TripLeg(4)))
        assertNull(side.streamVersion(oursMissing))

        // a negative version
        val theirsNegative = side.newStream()
        side.jvmStart(theirsNegative, TripStarted("ann", 3), TripLeg(5))
        refusedThenSave(theirsNegative, """"expected":-1,"events":[{"kind":"leg","km":3}]""")
        assertEquals(listOf(1L, 2L, 3L), side.versions(theirsNegative))

        val oursNegative = side.newStream()
        side.jvmStart(oursNegative, TripStarted("ann", 3), TripLeg(5))
        assertEquals(0, jvmRefusedThenSave(oursNegative, -1, null, TripLeg(3)))
        assertEquals(listOf(1L, 2L), side.versions(oursNegative))

        Results.line(file, "- ${label(keyed)}: an append refused for an expected version below its events " +
            "(a stored stream, after a plain append in the session, a stream not stored, a negative version): Marten's next save " +
            "stores the refused call's events with no version check; the JVM's session holds nothing of the call and stores nothing of it")
    }
}
