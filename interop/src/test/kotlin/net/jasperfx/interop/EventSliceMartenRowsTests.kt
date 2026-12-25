package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * What released Marten writes for the first event slice (#8), measured before the JVM side was built and kept as the
 * record of it: the rows of `mt_streams` and `mt_events` after a start, a plain append and the three fetches for
 * writing, the snapshot tables' version columns, and what a snapshot's row holds after each kind of write. The rows
 * are written to `build/spike-results/event-slice-marten-rows.md`; the assertions pin the points the JVM's own
 * writes are held to in `EventSliceInteropTests`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventSliceMartenRowsTests {
    private val file = "event-slice-marten-rows"
    private val schema = InteropShapes.schemaFor(InteropShapes.EVENT_SLICE, "_marten_rows")
    private val keyedSchema = InteropShapes.schemaFor(InteropShapes.EVENT_SLICE_STRING, "_marten_rows")
    private lateinit var ds: HikariDataSource
    private lateinit var keyedDs: HikariDataSource

    @BeforeAll
    fun createSchemas() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", InteropShapes.EVENT_SLICE, schema)
        DotnetHarness.run("create-schema", InteropShapes.EVENT_SLICE_STRING, keyedSchema)
        ds = dataSourceIn(schema)
        keyedDs = dataSourceIn(keyedSchema)
        Results.line(file, "# What Marten ${DotnetHarness.martenVersion} writes for the first event slice (PostgreSQL ${postgresMajor()})")
    }

    @AfterAll
    fun close() {
        if (::ds.isInitialized) ds.close()
        if (::keyedDs.isInitialized) keyedDs.close()
    }

    private fun rows(from: HikariDataSource, sql: String, vararg values: Any): List<Map<String, String?>> =
        from.connection.use { c ->
            c.prepareStatement(sql).use { s ->
                values.forEachIndexed { i, v -> s.setObject(i + 1, v) }
                s.executeQuery().use { rs ->
                    val meta = rs.metaData
                    val out = ArrayList<Map<String, String?>>()
                    while (rs.next()) {
                        val row = LinkedHashMap<String, String?>()
                        for (i in 1..meta.columnCount) row[meta.getColumnLabel(i)] = rs.getString(i)
                        out += row
                    }
                    out
                }
            }
        }

    private fun dump(title: String, from: HikariDataSource, sql: String): List<Map<String, String?>> {
        val found = rows(from, sql)
        Results.line(file, "")
        Results.line(file, "## $title")
        Results.line(file, "")
        if (found.isEmpty()) Results.line(file, "(no rows)")
        for (row in found) Results.line(file, "- " + row.entries.joinToString("; ") { "${it.key}=${it.value}" })
        return found
    }

    private fun steps(shape: String, inSchema: String, vararg steps: String): List<JsonNode> {
        val answer = DotnetHarness.run("event-calls", shape, inSchema, """{"steps":[${steps.joinToString(",")}]}""")
        val results = answer["steps"].items()
        for (r in results) {
            Results.line(file, "- step: " + DotnetHarness.json.writeValueAsString(r))
        }
        return results
    }

    /** One step, then the row each snapshot table holds for [stream]: what that step's commit left. */
    private fun stepThenSnapshots(stream: UUID, step: String): JsonNode {
        val result = steps(InteropShapes.EVENT_SLICE, schema, step).single()
        for (table in listOf("mt_doc_interoptrip", "mt_doc_interoptriptotal", "mt_doc_interoptripmeter", "mt_doc_interoptripflag")) {
            val found = rows(ds, "select mt_version, data from $table where id = ?", stream) // sql-gate: a table name from the list above
            Results.line(file, "  - $table: " + (found.singleOrNull()?.let { "mt_version=${it["mt_version"]}; data=${it["data"]}" } ?: "(no row)"))
        }
        return result
    }

    @Test
    fun what_marten_writes_for_guid_streams() {
        val trip = UUID.randomUUID()
        val untyped = UUID.randomUUID()
        val appendedOnly = UUID.randomUUID()
        val fetchedNew = UUID.randomUUID()

        Results.line(file, "")
        Results.line(file, "## The steps, Guid streams, each followed by the stream's snapshot rows")
        Results.line(file, "")
        val start = stepThenSnapshots(trip, """{"op":"start","stream":"$trip","aggregate":"trip","events":[{"kind":"started","rider":"ann"},{"kind":"leg","km":5}]}""")
        stepThenSnapshots(trip, """{"op":"append","stream":"$trip","events":[{"kind":"leg","km":7}]}""")
        stepThenSnapshots(trip, """{"op":"read","stream":"$trip","snapshots":["trip","total","meter","flag"]}""")
        stepThenSnapshots(trip, """{"op":"append","stream":"$trip","events":[{"kind":"leg","km":1},{"kind":"leg","km":1}]}""")
        stepThenSnapshots(trip, """{"op":"fetch","stream":"$trip","aggregate":"trip","events":[{"kind":"leg","km":2}]}""")
        stepThenSnapshots(trip, """{"op":"fetch","stream":"$trip","aggregate":"total","expected":6,"events":[{"kind":"leg","km":1}]}""")
        stepThenSnapshots(trip, """{"op":"fetch","stream":"$trip","aggregate":"log","exclusive":true,"events":[{"kind":"ended"}]}""")
        val stale = stepThenSnapshots(trip, """{"op":"fetch","stream":"$trip","aggregate":"trip","expected":2,"events":[{"kind":"leg","km":9}]}""")
        val again = stepThenSnapshots(trip, """{"op":"start","stream":"$trip","aggregate":"trip","events":[{"kind":"started","rider":"bob"}]}""")
        stepThenSnapshots(trip, """{"op":"fetch","stream":"$trip","aggregate":"meter","events":[]}""")
        stepThenSnapshots(trip, """{"op":"fetch","stream":"$trip","aggregate":"flag","events":[{"kind":"leg","km":4}]}""")
        stepThenSnapshots(untyped, """{"op":"start","stream":"$untyped","aggregate":"none","events":[{"kind":"started","rider":"cat"}]}""")
        stepThenSnapshots(appendedOnly, """{"op":"append","stream":"$appendedOnly","events":[{"kind":"leg","km":3}]}""")
        stepThenSnapshots(appendedOnly, """{"op":"append","stream":"$appendedOnly","events":[{"kind":"leg","km":4}]}""")
        stepThenSnapshots(fetchedNew, """{"op":"fetch","stream":"$fetchedNew","aggregate":"trip","events":[{"kind":"started","rider":"dan"}]}""")
        stepThenSnapshots(fetchedNew, """{"op":"fetch","stream":"$fetchedNew","aggregate":"log","events":[]}""")
        stepThenSnapshots(trip, """{"op":"read","stream":"$trip","snapshots":["trip","total","meter","flag"]}""")

        dump("mt_streams", ds, "select id, type, version, timestamp, created, tenant_id, is_archived from mt_streams order by created, id")
        dump("mt_events", ds,
            "select seq_id, id, stream_id, version, type, mt_dotnet_type, data, timestamp, tenant_id, is_archived from mt_events order by seq_id")
        dump("The version column of each snapshot table", ds,
            "select table_name, column_name, data_type, column_default, is_nullable from information_schema.columns " +
                "where table_schema = current_schema() and table_name like 'mt_doc_interoptrip%' and column_name like 'mt_%' order by table_name, ordinal_position")

        assertEquals(true, start["ok"].asBoolean(), "the start")
        assertEquals("JasperFx.ConcurrencyException", stale["error"].asString(), "a fetch for writing that expects a version the stream has passed")
        assertEquals("JasperFx.Events.ExistingStreamIdCollisionException", again["error"].asString(), "a start of a stream that exists")
        assertEquals("9", rows(ds, "select version from mt_streams where id = ?", trip).single()["version"], "the stream after every write that was not refused")
    }

    /**
     * A save that fails AFTER its append ran: `mt_quick_append_events` drew the events' sequences, and a later
     * operation of the same batch failed (an insert of a document whose id is stored). Marten copies the sequences
     * the function answered onto the events before the failure surfaces, and writes tombstone events with those
     * sequences in a batch of its own, so the rolled-back sequences leave no gap (marten#5454, #4765,
     * `EventGraph.TryCreateTombstoneBatch`). A tombstone's version is its sequence, not the version its event would
     * have had: another stream is started first here, so that the two differ. Recorded here; the JVM's side of this
     * case is `EventTombstoneInteropTests` (#43).
     *
     * Marten queues the tombstone write off the failing save's path (marten#5688), and the console waits for it
     * before it disposes its store: left to itself, a process that ends right after a failed save can end without
     * the write (`interop/README.md`, finding 11, has the measurement).
     */
    @Test
    fun what_marten_leaves_when_a_save_fails_behind_its_append() {
        val tombstones = InteropShapes.schemaFor(InteropShapes.EVENT_SLICE, "_marten_tombstones")
        DotnetHarness.run("create-schema", InteropShapes.EVENT_SLICE, tombstones)
        dataSourceIn(tombstones).use { from ->
            val trip = UUID.randomUUID()
            Results.line(file, "")
            Results.line(file, "## A save that fails behind its append: the steps")
            Results.line(file, "")
            // another stream first, so that the trip's versions are not its events' sequences
            steps(InteropShapes.EVENT_SLICE, tombstones,
                """{"op":"start","stream":"${UUID.randomUUID()}","aggregate":"none","events":[{"kind":"leg","km":1}]}""",
                """{"op":"start","stream":"$trip","aggregate":"trip","events":[{"kind":"started","rider":"ann"},{"kind":"leg","km":5}]}""")
            val failed = steps(InteropShapes.EVENT_SLICE, tombstones,
                """{"op":"append-then-fail","stream":"$trip","events":[{"kind":"leg","km":7},{"kind":"leg","km":8}]}""").single()
            val streams = dump("mt_streams after the failed save", from, "select id, type, version, tenant_id from mt_streams order by created, id")
            val after = dump("mt_events after the failed save", from,
                "select seq_id, stream_id, version, type, mt_dotnet_type, data from mt_events order by seq_id")
            steps(InteropShapes.EVENT_SLICE, tombstones, """{"op":"append","stream":"$trip","events":[{"kind":"leg","km":9}]}""")
            val all = dump("mt_events after the next append", from, "select seq_id, stream_id, version, type from mt_events order by seq_id")
            val sequences = all.map { it["seq_id"]!!.toLong() }
            val gapless = sequences == (1L..sequences.size).toList()
            Results.line(file, "")
            Results.line(file, "- the sequences the failed save's events carried: ${failed["events"].items().map { it["sequence"].asLong() }}")
            Results.line(file, "- seq_id after the next append: $sequences; gapless: $gapless")

            assertEquals(false, failed["ok"].asBoolean(), "the insert of a stored id fails the save: $failed")
            assertEquals("JasperFx.DocumentAlreadyExistsException", failed["error"].asString(), "$failed")
            // the failed append is not in the stream, and the next one takes the version it would have had
            assertEquals("2", streams.single { it["id"] == trip.toString() }["version"])
            assertEquals("3", rows(from, "select version from mt_streams where id = ?", trip).single()["version"])
            assertEquals(listOf("3"), all.filter { it["seq_id"] == "6" }.map { it["version"] })
            // what the JVM is held to later: Marten knew the sequences, and filled them under its tombstone stream
            assertEquals(listOf(4L, 5L), failed["events"].items().map { it["sequence"].asLong() }, "Marten copied the function's sequences onto the events")
            assertEquals(listOf(3L, 4L), failed["events"].items().map { it["version"].asLong() })
            val tombstoneStream = streams.single { it["type"] == null && it["version"] == "0" }
            val written = after.filter { it["stream_id"] == tombstoneStream["id"] }
            assertEquals(listOf("4", "5"), written.map { it["seq_id"] })
            assertEquals(listOf("4", "5"), written.map { it["version"] }, "a tombstone's version is its sequence")
            assertEquals(setOf("tombstone"), written.map { it["type"] }.toSet())
            assertEquals(setOf("JasperFx.Events.Tombstone, JasperFx.Events"), written.map { it["mt_dotnet_type"] }.toSet())
            assertEquals(setOf("{}"), written.map { it["data"] }.toSet())
            assertEquals(true, gapless, "the tombstones leave no gap: $sequences")
        }
    }

    @Test
    fun what_marten_writes_for_string_keyed_streams() {
        val trip = "trip-" + UUID.randomUUID()
        val fetchedNew = "trip-" + UUID.randomUUID()

        Results.line(file, "")
        Results.line(file, "## The steps, string-keyed streams")
        Results.line(file, "")
        val results = steps(InteropShapes.EVENT_SLICE_STRING, keyedSchema,
            """{"op":"start","stream":"$trip","aggregate":"trip","events":[{"kind":"started","rider":"ann"},{"kind":"leg","km":5}]}""",
            """{"op":"append","stream":"$trip","events":[{"kind":"leg","km":7}]}""",
            """{"op":"fetch","stream":"$trip","aggregate":"trip","events":[{"kind":"leg","km":2}]}""",
            """{"op":"fetch","stream":"$trip","aggregate":"log","exclusive":true,"events":[{"kind":"ended"}]}""",
            """{"op":"fetch","stream":"$fetchedNew","aggregate":"total","events":[{"kind":"started","rider":"dan"}]}""",
            """{"op":"read","stream":"$trip","snapshots":["trip","total"]}""",
        )

        dump("mt_streams, string keys", keyedDs, "select id, type, version, tenant_id, is_archived from mt_streams order by created, id")
        dump("mt_events, string keys", keyedDs, "select seq_id, stream_id, version, type, mt_dotnet_type, data, tenant_id from mt_events order by seq_id")
        dump("The id and version columns of each snapshot table, string keys", keyedDs,
            "select table_name, column_name, data_type, column_default from information_schema.columns " +
                "where table_schema = current_schema() and table_name like 'mt_doc_interopkeyedtrip%' and column_name in ('id', 'mt_version') order by table_name, ordinal_position")
        dump("mt_doc_interopkeyedtrip", keyedDs, "select id, mt_version, mt_dotnet_type, data from mt_doc_interopkeyedtrip order by id")
        dump("mt_doc_interopkeyedtriptotal", keyedDs, "select id, mt_version, mt_dotnet_type, data from mt_doc_interopkeyedtriptotal order by id")

        assertEquals(true, results[0]["ok"].asBoolean(), "the start")
        assertEquals("5", rows(keyedDs, "select version from mt_streams where id = ?", trip).single()["version"])
    }

    /**
     * A snapshot's write reads `mt_streams` (`UseVersionFromMatchingStream`), and nothing in Marten 10.7.0 makes the
     * snapshot's storage wait for the event tables: in a schema Marten creates as it goes (`AutoCreate.All`), an
     * inline snapshot type stored before any event was appended is refused by the server. A load of it is not: its
     * statement reads the snapshot's table alone. The JVM store creates the event tables first
     * (`InlineSnapshotTests.a_snapshot_type_stored_before_any_event_finds_the_event_tables`).
     */
    @Test
    fun what_marten_does_with_a_snapshot_type_stored_before_any_event() {
        val fresh = InteropShapes.schemaFor(InteropShapes.EVENT_SLICE, "_marten_snapshot_first")
        val answer = DotnetHarness.run("snapshot-before-events", InteropShapes.EVENT_SLICE, fresh)
        Results.line(file, "")
        Results.line(file, "## A snapshot type before any event, in a schema Marten creates as it goes (AutoCreate.All)")
        Results.line(file, "")
        Results.line(file, "- the load: ${DotnetHarness.json.writeValueAsString(answer["load"])}; tables after it: ${answer["tablesAfterLoad"].items().map { it.asString() }}")
        Results.line(file, "- the store and save: ${DotnetHarness.json.writeValueAsString(answer["save"])}; tables after it: ${answer["tablesAfterStore"].items().map { it.asString() }}")

        assertEquals(true, answer["load"]["ok"].asBoolean(), "a load reads the snapshot's table alone")
        assertEquals(false, answer["load"]["found"].asBoolean())
        assertEquals(listOf("mt_doc_interoptrip"), answer["tablesAfterLoad"].items().map { it.asString() }, "and creates no event table")
        assertEquals(false, answer["save"]["ok"].asBoolean(), "the snapshot's write reads mt_streams, which is not there")
        assertEquals("Marten.Exceptions.MartenCommandException", answer["save"]["error"].asString())
        assertEquals("42P01", answer["save"]["sqlState"].asString())
        assertEquals(listOf("mt_doc_interoptrip"), answer["tablesAfterStore"].items().map { it.asString() })
    }

    /**
     * A save prepares its events (their timestamps, the session's metadata) before its before-save listeners run
     * (`DocumentSessionBase.SaveChanges`: `ProcessEventsAsync`, then `BeforeSaveChangesAsync`). Three things follow,
     * each pinned here so that a fix upstream shows as a failing test:
     *
     * 1. what a listener sets on the session is not on that save's events;
     * 2. an event a listener appends to a stream of the save is written unprepared, with a timestamp of
     *    `-infinity` and none of the session's metadata, and a stream a listener starts is lost without a word,
     *    also at the session's next save;
     * 3. a document a listener stores is stored.
     *
     * The JVM does the first and the third, and refuses the appends of the second
     * (`EventAppendTests.a_before_save_listener_that_appends_to_a_stream_of_the_save_is_refused`).
     */
    @Test
    fun what_marten_does_with_what_a_before_save_listener_sets_and_appends() {
        val listened = InteropShapes.schemaFor(InteropShapes.METADATA, "_marten_listener")
        DotnetHarness.run("create-schema", InteropShapes.METADATA, listened)
        val answer = DotnetHarness.run("listener-metadata", InteropShapes.METADATA, listened)
        val added = answer["addedByABeforeSaveListener"]
        Results.line(file, "")
        Results.line(file, "## A before-save listener and the events of its save (every metadata column kept)")
        Results.line(file, "")
        Results.line(file, "- values set on the session before the append: ${DotnetHarness.json.writeValueAsString(answer["setBeforeTheAppend"])}")
        Results.line(file, "- values a listener set on the session at the save: ${DotnetHarness.json.writeValueAsString(answer["setByABeforeSaveListener"])}")
        Results.line(file, "- a listener that appends to a stream of the save, starts another and stores a document, after the save: ${DotnetHarness.json.writeValueAsString(added["afterTheSave"])}")
        Results.line(file, "- the session's second save: ${DotnetHarness.json.writeValueAsString(added["secondSave"])}; after it: ${DotnetHarness.json.writeValueAsString(added["afterASecondSave"])}")

        fun JsonNode.text(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

        val before = answer["setBeforeTheAppend"]
        assertEquals(listOf("trace-1", "span-9", "pat"), listOf(before.text("correlationId"), before.text("causationId"), before.text("userName")))
        assertEquals("eu", DotnetHarness.json.readTree(before.text("headers"))["region"].asString())

        val late = answer["setByABeforeSaveListener"]
        assertEquals(1, answer["listenerCalls"].asInt())
        assertEquals("trace-1", late.text("correlationId"), "set before the append")
        assertEquals(listOf<String?>(null, null, null), listOf(late.text("causationId"), late.text("userName"), late.text("headers")), "set by the listener")

        assertEquals(1, added["listenerCalls"].asInt())
        for (state in listOf(added["afterTheSave"], added["afterASecondSave"])) {
            val rows = state["sameStreamRows"].items()
            assertEquals(listOf(1L, 2L), rows.map { it["version"].asLong() }, "the listener's event is written")
            assertEquals(listOf("trip_started", "trip_leg"), rows.map { it.text("type") })
            // the session's own event was prepared
            assertEquals(listOf("trace-2", "cy"), listOf(rows[0].text("correlationId"), rows[0].text("userName")))
            assertTrue(rows[0].text("timestamp")!!.startsWith("20"), rows[0].text("timestamp"))
            // the listener's was not
            assertEquals("-infinity", rows[1].text("timestamp"))
            assertEquals(listOf<String?>(null, null, null, null),
                listOf(rows[1].text("correlationId"), rows[1].text("causationId"), rows[1].text("userName"), rows[1].text("headers")))
            assertEquals(2L, state["sameStreamVersion"].asLong())
            // the stream the listener started is not there, and the document it stored is
            assertTrue(state["otherStreamVersion"].isNull, "the stream a listener starts is lost")
            assertEquals(0L, state["otherStreamEvents"].asLong())
            assertEquals(true, state["documentStored"].asBoolean())
        }
        assertEquals(true, added["secondSave"]["ok"].asBoolean())
    }
}
