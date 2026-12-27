package net.jasperfx.interop

import net.jasperfx.events.Tombstone
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.testing.OpaqueConnections
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/**
 * Tombstones both ways against released .NET Marten (#43), on schemas .NET created: the tombstones of a failed save
 * either runtime wrote are the same rows, each runtime reads the other's tombstone stream as tombstones, and each
 * appends and reads past them. Then, on schemas of its own, a save the server refuses behind its append: Marten fills it,
 * and so does the JVM (#54, `RefusedSaveInteropTests` for every kind of refusal), but on a connection that does not
 * unwrap to the driver's, where it leaves a gap.
 *
 * Marten's failed save is an append followed, in the same batch, by queued SQL the server refuses (the console's
 * step `append-then-refused-sql`): Npgsql hands over the append's answer before the error, so Marten knows the
 * sequences. The JVM's failed save for the rows is one the store refuses on reading an answer ([FailingOperation]):
 * that is the kind whose sequences the JVM knows.
 *
 * Every console call is a process of its own, and the console waits for Marten's pending tombstone writes before it
 * disposes its store. The JVM's stores are closed, which waits for theirs.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventTombstoneInteropTests {
    private val file = "event-tombstones-interop"

    /** One configuration: a shape, the schema .NET created for it, and the alias a tombstone is stored under there. */
    class Config(val shape: String, val keyed: Boolean, val alias: String, suffix: String = "_tombstones") {
        val schema: String = InteropShapes.schemaFor(shape, suffix)

        fun newStream(): String = if (keyed) "trip/" + UUID.randomUUID() else UUID.randomUUID().toString()

        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)

        fun store(): DocumentStore = JvmStoreSchema.storeFor(shape, schema, TestDataSource())

        fun dotnet(vararg steps: String): List<JsonNode> =
            DotnetHarness.run("event-calls", shape, schema, """{"steps":[${steps.joinToString(",")}]}""")["steps"].items()

        fun rows(sql: String, vararg values: Any): List<List<String?>> = rowsIn(schema, sql, *values)

        fun quoted(stream: String): String = DotnetHarness.json.writeValueAsString(stream)

        override fun toString(): String = shape
    }

    private val rowConfigs = listOf(
        Config(InteropShapes.EVENT_SLICE_LIVE, keyed = false, alias = "tombstone"),
        Config(InteropShapes.EVENT_SLICE_LIVE_STRING, keyed = true, alias = "tombstone"),
        // the alias under the full naming style is the .NET type's full name
        Config(EventOptionShapes.NAMES_FULL, keyed = false, alias = "JasperFx.Events.Tombstone"),
        // every metadata column, for both identities: a tombstone has none of them set
        Config(EventOptionShapes.metadata(keyed = false, bits = 15), keyed = false, alias = "tombstone"),
        Config(EventOptionShapes.metadata(keyed = true, bits = 15), keyed = true, alias = "tombstone"),
        // the Quick append mode, whose append goes through the function without timestamps
        Config(EventOptionShapes.append(EventOptionShapes.QUICK, keyed = false), keyed = false, alias = "tombstone"),
        Config(EventOptionShapes.append(EventOptionShapes.QUICK, keyed = true), keyed = true, alias = "tombstone"),
    )

    private val gapConfigs = listOf(
        Config(InteropShapes.EVENT_SLICE_LIVE, keyed = false, alias = "tombstone", suffix = "_sequence_gap"),
        Config(InteropShapes.EVENT_SLICE_LIVE_STRING, keyed = true, alias = "tombstone", suffix = "_sequence_gap"),
    )

    fun rowConfigs(): List<Config> = rowConfigs

    fun gapConfigs(): List<Config> = gapConfigs

    @BeforeAll
    fun createSchemas() {
        DotnetHarness.assumeAvailable()
        for (config in rowConfigs + gapConfigs) DotnetHarness.run("create-schema", config.shape, config.schema)
        Results.line(file, "# Tombstones both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
    }

    private fun appendTo(session: DocumentSession, config: Config, stream: String, vararg events: Any) =
        if (config.keyed) session.events.append(stream, *events) else session.events.append(UUID.fromString(stream), *events)

    private fun jvmStart(store: DocumentStore, config: Config, stream: String) = store.lightweightSession().use { session ->
        if (config.keyed) session.events.startStream(stream, TripStarted("ann", 1), TripLeg(5))
        else session.events.startStream(UUID.fromString(stream), TripStarted("ann", 1), TripLeg(5))
        session.saveChanges()
    }

    private fun jvmEvents(store: DocumentStore, config: Config, stream: String) = store.querySession().use { session ->
        if (config.keyed) session.events.fetchStream(stream) else session.events.fetchStream(UUID.fromString(stream))
    }

    private val startSteps = """"aggregate":"none","events":[{"kind":"started","rider":"ann"},{"kind":"leg","km":5}]"""
    private val twoLegs = """"events":[{"kind":"leg","km":7},{"kind":"leg","km":8}]"""

    /** Every column of the tombstone events at [sequences] but the ones that differ row by row, as JSON text. */
    private fun tombstoneRows(config: Config, sequences: List<Long>): List<List<String?>> = config.rows(
        "select seq_id, version, stream_id::text, (to_jsonb(e) - 'seq_id' - 'version' - 'stream_id' - 'id')::text " +
            "from mt_events e where seq_id = any(?) order by seq_id", sequences.toLongArray())

    /** Every column of a stream's row but its id and the two times of its writing, as JSON text. */
    private fun streamRow(config: Config, id: String): String? = config.rows(
        "select (to_jsonb(s) - 'id' - 'timestamp' - 'created')::text from mt_streams s where id = ?", config.bound(id)).singleOrNull()?.get(0)

    @ParameterizedTest(name = "{0}")
    @MethodSource("rowConfigs")
    fun `a tombstone is the same row from either runtime and each reads the other's`(config: Config) {
        val martenStream = config.newStream()
        val jvmStream = config.newStream()

        // ---- Marten's failed save, in a process of its own
        val marten = config.dotnet(
            """{"op":"start","stream":${config.quoted(martenStream)},$startSteps}""",
            """{"op":"append-then-refused-sql","stream":${config.quoted(martenStream)},$twoLegs}""")
        assertTrue(marten[0]["ok"].asBoolean(), "Marten's start: ${marten[0]}")
        assertFalse(marten[1]["ok"].asBoolean(), "the queued SQL fails Marten's save: ${marten[1]}")
        assertEquals("22012", marten[1]["sqlState"].asString(), "${marten[1]}")
        val martenSequences = marten[1]["events"].items().map { it["sequence"].asLong() }
        assertEquals(2, martenSequences.count { it != 0L }, "Marten copied the function's sequences onto the events: ${marten[1]}")

        // ---- the JVM's failed save, on a store that is then closed: the close waits for the tombstones
        val jvmSequences = config.store().use { store ->
            jvmStart(store, config, jvmStream)
            store.lightweightSession().use { session ->
                val action = appendTo(session, config, jvmStream, TripLeg(7), TripLeg(8))
                session.queueOperation(FailingOperation())
                assertThrows(ArithmeticException::class.java) { session.saveChanges() }
                action.events().map { it.sequence() }
            }
        }
        assertEquals(2, jvmSequences.count { it != 0L }, "the JVM read the function's sequences: $jvmSequences")

        // ---- the rows
        val martenRows = tombstoneRows(config, martenSequences)
        val jvmRows = tombstoneRows(config, jvmSequences)
        assertEquals(martenSequences, martenRows.map { it[0]!!.toLong() }, "Marten's tombstones are at the sequences its save drew")
        assertEquals(jvmSequences, jvmRows.map { it[0]!!.toLong() }, "the JVM's tombstones are at the sequences its save drew, read with no wait after the close")
        for (row in martenRows + jvmRows) assertEquals(row[0], row[1], "a tombstone's version is its sequence: $row")
        val martenTombstoneStream = martenRows.map { it[2]!! }.toSet().single()
        val jvmTombstoneStream = jvmRows.map { it[2]!! }.toSet().single()
        if (config.keyed) {
            assertEquals(Tombstone.STREAM_KEY, martenTombstoneStream)
            assertEquals(Tombstone.STREAM_KEY, jvmTombstoneStream, "one tombstone stream for both under string keys")
        } else {
            assertNotEquals(martenTombstoneStream, jvmTombstoneStream, "each process has a tombstone stream of its own under Guid ids")
        }
        val rest = (martenRows + jvmRows).map { it[3] }.toSet()
        assertEquals(1, rest.size, "every other column of a tombstone is the same from either runtime: $rest")
        val columns = DotnetHarness.json.readTree(rest.single())
        assertEquals(config.alias, columns["type"].asString())
        assertEquals(Tombstone.DOTNET_TYPE_NAME, columns["mt_dotnet_type"].asString())
        assertEquals("{}", DotnetHarness.json.writeValueAsString(columns["data"]))
        assertEquals("-infinity", columns["timestamp"].asString())
        assertEquals(streamRow(config, martenTombstoneStream), streamRow(config, jvmTombstoneStream), "and so is the tombstone stream's row")
        Results.line(file, "")
        Results.line(file, "## `${config.shape}`")
        Results.line(file, "")
        Results.line(file, "- Marten's tombstones at seq_id $martenSequences under `$martenTombstoneStream`, the JVM's at $jvmSequences under `$jvmTombstoneStream`.")
        Results.line(file, "- every other column, the same from both: `${rest.single()}`")
        Results.line(file, "- the tombstone stream's row, the same from both: `${streamRow(config, jvmTombstoneStream)}`")

        // ---- a .NET process that has had no failed save reads the JVM's tombstones, and appends past them
        val read = config.dotnet(
            """{"op":"read","stream":${config.quoted(jvmTombstoneStream)},"snapshots":[],"log":false}""",
            """{"op":"read","stream":${config.quoted(jvmStream)},"snapshots":[],"log":false}""",
            """{"op":"append","stream":${config.quoted(jvmStream)},"events":[{"kind":"leg","km":9}]}""",
            """{"op":"read","stream":${config.quoted(jvmStream)},"snapshots":[],"log":false}""")
        assertTrue(read[0]["ok"].asBoolean(), "Marten reads the JVM's tombstone stream: ${read[0]}")
        assertEquals(0L, read[0]["version"].asLong(), "the tombstone stream is at version 0")
        val readByMarten = read[0]["events"].items().filter { it["sequence"].asLong() in jvmSequences }
        assertEquals(jvmSequences, readByMarten.map { it["sequence"].asLong() })
        for (event in readByMarten) {
            assertEquals("JasperFx.Events.Tombstone", event["clrType"].asString(), "$event")
            assertEquals(config.alias, event["eventTypeName"].asString())
            assertEquals(event["sequence"].asLong(), event["version"].asLong())
        }
        assertEquals(2L, read[1]["version"].asLong(), "the stream the JVM's failed save was for is where it was: ${read[1]}")
        assertTrue(read[2]["ok"].asBoolean(), "Marten appends to it: ${read[2]}")
        assertEquals(listOf(1L, 2L, 3L), read[3]["events"].items().map { it["version"].asLong() })

        // ---- a JVM store that has written no tombstone reads Marten's, and appends past them
        config.store().use { store ->
            val readByJvm = jvmEvents(store, config, martenTombstoneStream).filter { it.sequence() in martenSequences }
            assertEquals(martenSequences, readByJvm.map { it.sequence() })
            for (event in readByJvm) {
                assertInstanceOf(Tombstone::class.java, event.data())
                assertEquals(config.alias, event.eventTypeName())
                assertEquals(event.sequence(), event.version())
                assertEquals(Instant.parse("0001-01-01T00:00:00Z"), event.timestamp(), "the time nobody set is .NET's first instant")
            }
            assertEquals(listOf(1L, 2L), jvmEvents(store, config, martenStream).map { it.version() }, "the stream Marten's failed save was for is where it was")
            store.lightweightSession().use { session ->
                appendTo(session, config, martenStream, TripLeg(9))
                session.saveChanges()
            }
            assertEquals(listOf(1L, 2L, 3L), jvmEvents(store, config, martenStream).map { it.version() })
        }

        // ---- and nothing is left unfilled
        val (lastValue, highest, count) = config.rows("select (select last_value from mt_events_sequence), max(seq_id), count(*) from mt_events").single()
        assertEquals(lastValue, highest)
        assertEquals(highest, count, "seq_id runs from 1 with no gap")
    }

    /**
     * What is left of the difference (#43, #54): a save the server refuses behind its append, on a connection that does
     * not unwrap to pgJDBC's. Marten reads the append's answer before the error and fills the sequences with tombstones,
     * and the JVM does the same on the driver's own connections. Behind such a wrapper the driver hands over no answer
     * of a round trip that failed, so the JVM does not know the numbers, writes no tombstone for a guessed one and
     * leaves the gap; its observer is told.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("gapConfigs")
    fun `a save the server refuses behind its append is filled by both and left as a gap by the jvm on a connection that does not unwrap`(config: Config) {
        val martenStream = config.newStream()
        val jvmStream = config.newStream()
        fun sequence() = config.rows("select (select last_value from mt_events_sequence), coalesce(max(seq_id), 0), count(*) from mt_events").single().map { it!!.toLong() }

        // ---- the same save on Marten: two tombstones, no gap
        val marten = config.dotnet(
            """{"op":"start","stream":${config.quoted(martenStream)},$startSteps}""",
            """{"op":"append-then-refused-sql","stream":${config.quoted(martenStream)},$twoLegs}""")
        assertEquals("22012", marten[1]["sqlState"].asString(), "${marten[1]}")
        val afterMarten = sequence()
        assertEquals(listOf(4L, 4L, 4L), afterMarten, "Marten: the two events, two tombstones, and nothing unfilled")
        assertEquals("2", config.rows("select count(*) from mt_events where type = ?", config.alias).single()[0])

        // ---- the JVM, on the driver's connections: the same
        config.store().use { store ->
            val filled = config.newStream()
            jvmStart(store, config, filled)
            store.lightweightSession().use { session ->
                val action = appendTo(session, config, filled, TripLeg(7), TripLeg(8))
                session.queueSqlCommand("select 1 / 0")
                assertThrows(CommandException::class.java) { session.saveChanges() }
                assertEquals(listOf(7L, 8L), action.events().map { it.sequence() })
            }
        }
        assertEquals(listOf(8L, 8L, 8L), sequence(), "the JVM: the two events, two tombstones, and nothing unfilled")

        // ---- and on connections that do not unwrap: the two numbers are drawn, and nothing holds them
        val told = ArrayList<Pair<Int, String?>>()
        JvmStoreSchema.storeFor(config.shape, config.schema, OpaqueConnections(TestDataSource())) {
            it.observer(object : StoreObserver {
                override fun eventSequencesUnfilled(events: Int, sqlState: String?) { told.add(events to sqlState) }
            })
        }.use { store ->
            jvmStart(store, config, jvmStream)
            store.lightweightSession().use { session ->
                val action = appendTo(session, config, jvmStream, TripLeg(7), TripLeg(8))
                session.queueSqlCommand("select 1 / 0")
                assertThrows(CommandException::class.java) { session.saveChanges() }
                assertEquals(listOf(0L, 0L), action.events().map { it.sequence() }, "no answer of the round trip reached the session")
            }
        }
        val afterJvm = sequence()
        assertEquals(listOf(12L, 10L, 10L), afterJvm, "the JVM: the function drew 11 and 12, and no row holds them")
        assertEquals("4", config.rows("select count(*) from mt_events where type = ?", config.alias).single()[0], "no tombstone for a number nobody read")
        assertEquals(listOf<Pair<Int, String?>>(2 to "22012"), told)

        // ---- Marten reads the stream untouched, and its next append is one past the gap
        val read = config.dotnet(
            """{"op":"read","stream":${config.quoted(jvmStream)},"snapshots":[],"log":false}""",
            """{"op":"append","stream":${config.quoted(jvmStream)},"events":[{"kind":"leg","km":9}]}""",
            """{"op":"read","stream":${config.quoted(jvmStream)},"snapshots":[],"log":false}""")
        assertEquals(2L, read[0]["version"].asLong(), "the stream is where it was: ${read[0]}")
        assertEquals(listOf(1L, 2L), read[0]["events"].items().map { it["version"].asLong() })
        assertTrue(read[1]["ok"].asBoolean(), "${read[1]}")
        val appended = read[2]["events"].items().last()
        assertEquals(3L, appended["version"].asLong())
        assertEquals(13L, appended["sequence"].asLong(), "one past the gap")
        assertEquals(listOf("11", "12"), config.rows(
            "select g::text from generate_series(1, (select max(seq_id) from mt_events)) g where not exists (select 1 from mt_events e where e.seq_id = g) order by g",
        ).map { it[0] }, "the gap stays")
        Results.line(file, "")
        Results.line(file, "## A save the server refuses behind its append, `${config.shape}`")
        Results.line(file, "")
        Results.line(file, "- Marten ${DotnetHarness.martenVersion}: `${marten[1]["error"].asString()}` (SQLSTATE 22012); last_value, max(seq_id), count(*) = $afterMarten: two tombstones, no gap.")
        Results.line(file, "- the JVM: two tombstones at 7 and 8, no gap; on a connection that does not unwrap, last_value, max(seq_id), count(*) = $afterJvm: seq_id 11 and 12 are held by no row, and Marten's next append took 13.")
    }
}
