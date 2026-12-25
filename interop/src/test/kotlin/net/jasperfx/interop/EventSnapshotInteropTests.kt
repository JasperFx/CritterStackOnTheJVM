package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Inline single-stream snapshots both ways against released .NET Marten (#8), on one schema that .NET created, for
 * Guid stream ids and for string keys: a snapshot the JVM writes in the commit of its events is loaded by Marten as
 * a document, and the reverse; a snapshot goes on from the one the other runtime left; and the rows either runtime
 * writes to a snapshot's table are the same but for the runtime's own type name.
 *
 * The four Guid snapshots are the four ways a snapshot gets its version: an `int` member found by its name, a `long`
 * one on a projection with an explicit `evolve`, a revision member (.NET's `IRevisioned`, the JVM's `@Version`) and
 * none at all.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventSnapshotInteropTests {
    private companion object {
        /** The end of every string stream key of these tests. */
        const val QUOTED_SUFFIX = "-o'k"
    }

    private val file = "event-snapshot-interop"

    /** What the tests read of one snapshot, from either runtime. */
    private data class Trip(val rider: String, val legs: Int, val kilometres: Int, val ended: Boolean, val version: Long)

    private inner class Side(val keyed: Boolean) {
        val shape = if (keyed) InteropShapes.EVENT_SLICE_STRING else InteropShapes.EVENT_SLICE
        val schema = InteropShapes.schemaFor(shape, "_snapshots")
        val tables: List<String> =
            if (keyed) listOf("mt_doc_interopkeyedtrip", "mt_doc_interopkeyedtriptotal")
            else listOf("mt_doc_interoptrip", "mt_doc_interoptriptotal", "mt_doc_interoptripmeter", "mt_doc_interoptripflag")
        val snapshots: String = if (keyed) """["trip","total"]""" else """["trip","total","meter","flag"]"""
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

        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)

        fun dotnet(vararg steps: String): List<JsonNode> =
            DotnetHarness.run("event-calls", shape, schema, """{"steps":[${steps.joinToString(",")}]}""")["steps"].items()

        fun dotnetRead(stream: String): JsonNode {
            val read = dotnet("""{"op":"read","stream":${quoted(stream)},"snapshots":$snapshots}""").single()
            assertTrue(read["ok"].asBoolean(), "Marten's read: $read")
            return read["snapshots"]
        }

        fun jvmStart(stream: String, vararg events: Any) = store.lightweightSession().use { session ->
            if (keyed) session.events.startStream(InteropKeyedTrip::class.java, stream, *events)
            else session.events.startStream(InteropTrip::class.java, UUID.fromString(stream), *events)
            session.saveChanges()
        }

        fun jvmAppend(stream: String, vararg events: Any) = store.lightweightSession().use { session ->
            if (keyed) session.events.append(stream, *events) else session.events.append(UUID.fromString(stream), *events)
            session.saveChanges()
        }

        /** The trip snapshot as the JVM loads it: a document like any other. */
        fun jvmTrip(stream: String): Trip? = store.querySession().use { session ->
            if (keyed) session.load(InteropKeyedTrip::class.java, stream)?.let {
                assertEquals(stream, it.id)
                Trip(it.rider, it.legs, it.kilometres, it.ended, it.version.toLong())
            } else session.load(InteropTrip::class.java, UUID.fromString(stream))?.let {
                assertEquals(stream, it.id.toString())
                Trip(it.rider, it.legs, it.kilometres, it.ended, it.version.toLong())
            }
        }

        /** The total snapshot as the JVM loads it: its kilometres and its version. */
        fun jvmTotal(stream: String): Pair<Int, Long>? = store.querySession().use { session ->
            if (keyed) session.load(InteropKeyedTripTotal::class.java, stream)?.let { it.kilometres to it.version }
            else session.load(InteropTripTotal::class.java, UUID.fromString(stream))?.let { it.kilometres to it.version }
        }

        /** Every column of the snapshot's row but what differs by nature: its id, its time and the runtime's type name. */
        fun row(table: String, stream: String): String? = ds.connection.use { c ->
            c.prepareStatement(
                "select (to_jsonb(d) - 'id' - 'data' - 'mt_last_modified' - 'mt_dotnet_type' || jsonb_build_object('data', d.data - 'id'))::text " +
                    "from $table d where id = ?", // sql-gate: a table name from this class's own list
            ).use { s ->
                s.setObject(1, bound(stream))
                s.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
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
        Results.line(file, "# Inline snapshots both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
    }

    @AfterAll
    fun close() {
        guid.close()
        string.close()
    }

    private fun quoted(text: String): String = DotnetHarness.json.writeValueAsString(text)

    private fun assertOk(step: JsonNode, what: String) = assertTrue(step["ok"].asBoolean(), "$what: $step")

    /** Marten's load of one snapshot: the document as .NET holds it, and the revision its metadata reports. */
    private fun dotnetTrip(snapshots: JsonNode): Trip {
        val trip = snapshots["trip"]
        assertTrue(trip["found"].asBoolean(), "Marten did not find the trip snapshot: $snapshots")
        val document = trip["document"]
        assertEquals(trip["revision"].asLong(), document["Version"].asLong(), "the version Marten puts on the document it loads is the row's revision")
        return Trip(document["Rider"].asString(), document["Legs"].asInt(), document["Kilometres"].asInt(), document["Ended"].asBoolean(), trip["revision"].asLong())
    }

    // ------------------------------------------------------------ the JVM writes, .NET loads

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_inline_snapshot_the_jvm_wrote_is_loaded_by_dotnet_as_a_document(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        side.jvmStart(stream, TripStarted("ann", 3), TripLeg(5))

        var snapshots = side.dotnetRead(stream)
        assertEquals(Trip("ann", 1, 5, false, 2), dotnetTrip(snapshots))
        assertEquals(5, snapshots["total"]["document"]["Kilometres"].asInt())
        assertEquals(2L, snapshots["total"]["revision"].asLong())
        if (!keyed) {
            assertEquals(1, snapshots["meter"]["document"]["Legs"].asInt())
            assertEquals(2L, snapshots["meter"]["revision"].asLong())
            assertFalse(snapshots["flag"]["found"].asBoolean(), "no event of the stream is one the flag takes: $snapshots")
        }

        // a plain append: the snapshot is read, folded and stored again by the JVM, at the stream's new version
        side.jvmAppend(stream, TripLeg(7), TripEnded(true))
        snapshots = side.dotnetRead(stream)
        assertEquals(Trip("ann", 2, 12, true, 4), dotnetTrip(snapshots))
        assertEquals(12, snapshots["total"]["document"]["Kilometres"].asInt())
        assertEquals(4L, snapshots["total"]["revision"].asLong())
        assertEquals(4L, snapshots["total"]["document"]["Version"].asLong())
        if (!keyed) {
            assertEquals(2, snapshots["meter"]["document"]["Legs"].asInt())
            assertEquals(4L, snapshots["meter"]["revision"].asLong())
            assertTrue(snapshots["flag"]["found"].asBoolean(), "the flag takes the event that ended the trip: $snapshots")
            assertTrue(snapshots["flag"]["document"]["Ended"].asBoolean())
            assertEquals(4L, snapshots["flag"]["revision"].asLong())
        }
    }

    // ------------------------------------------------------------ .NET writes, the JVM loads

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun an_inline_snapshot_dotnet_wrote_is_loaded_by_the_jvm_as_a_document(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        assertOk(side.dotnet(
            """{"op":"start","stream":${quoted(stream)},"aggregate":"trip","events":[{"kind":"started","rider":"bob","seats":2},{"kind":"leg","km":4}]}""",
        ).single(), "Marten's start")

        assertEquals(Trip("bob", 1, 4, false, 2), side.jvmTrip(stream))
        assertEquals(4 to 2L, side.jvmTotal(stream))

        assertOk(side.dotnet("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":6},{"kind":"ended","paid":true}]}""").single(),
            "Marten's append")

        // Marten stores 0 in the JSON's version after a plain append; the JVM's load takes the version from the column
        assertEquals(Trip("bob", 2, 10, true, 4), side.jvmTrip(stream))
        assertEquals(10 to 4L, side.jvmTotal(stream))
        if (!keyed) side.store.querySession().use { session ->
            val id = UUID.fromString(stream)
            val meter = session.load(InteropTripMeter::class.java, id)!!
            assertEquals(2, meter.legs)
            assertEquals(4, meter.version)
            assertEquals(4L, session.metadataFor(meter)!!.currentRevision)
            assertTrue(session.load(InteropTripFlag::class.java, id)!!.ended)
        }
    }

    // ------------------------------------------------------------ each goes on from the other's snapshot

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun a_snapshot_goes_on_from_the_one_the_other_runtime_left(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()

        side.jvmStart(stream, TripStarted("cy", 4), TripLeg(1))
        assertOk(side.dotnet("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":2}]}""").single(), "Marten's append")
        assertEquals(Trip("cy", 2, 3, false, 3), side.jvmTrip(stream))

        side.jvmAppend(stream, TripLeg(4))
        assertEquals(Trip("cy", 3, 7, false, 4), dotnetTrip(side.dotnetRead(stream)))

        assertOk(side.dotnet("""{"op":"append","stream":${quoted(stream)},"events":[{"kind":"leg","km":8},{"kind":"ended","paid":false}]}""").single(),
            "Marten's second append")
        val last = side.dotnetRead(stream)
        assertEquals(Trip("cy", 4, 15, true, 6), dotnetTrip(last))
        assertEquals(Trip("cy", 4, 15, true, 6), side.jvmTrip(stream))
        assertEquals(15 to 6L, side.jvmTotal(stream))
        assertEquals(15, last["total"]["document"]["Kilometres"].asInt())
        assertEquals(6L, last["total"]["revision"].asLong())

    }

    // ------------------------------------------------------------ the rows

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun the_snapshot_rows_either_runtime_writes_are_the_same(keyed: Boolean) {
        val side = side(keyed)
        val jvm = side.newStream()
        val dotnet = side.newStream()
        Results.line(file, "")
        Results.line(file, "## The snapshot rows of each runtime, ${if (keyed) "string keys" else "Guid ids"}")

        fun compare(after: String) {
            for (table in side.tables) {
                val mine = side.row(table, jvm)
                val theirs = side.row(table, dotnet)
                Results.line(file, "- $after, $table, the JVM: ${mine ?: "(no row)"}")
                Results.line(file, "- $after, $table, Marten:  ${theirs ?: "(no row)"}")
                assertEquals(theirs, mine, "$after: $table")
            }
        }

        // a start: each event's version is known, so the JSON holds the stream's version too
        side.jvmStart(jvm, TripStarted("dee", 2), TripLeg(5))
        assertOk(side.dotnet(
            """{"op":"start","stream":${quoted(dotnet)},"aggregate":"trip","events":[{"kind":"started","rider":"dee","seats":2},{"kind":"leg","km":5}]}""",
        ).single(), "Marten's start")
        compare("a start")
        assertTrue(side.row(side.tables[0], jvm)!!.contains("\"mt_version\": 2"), side.row(side.tables[0], jvm))

        // a plain append: the version is not known before the save, so the JSON holds 0 and the column the stream's version
        side.jvmAppend(jvm, TripLeg(7))
        assertOk(side.dotnet("""{"op":"append","stream":${quoted(dotnet)},"events":[{"kind":"leg","km":7}]}""").single(), "Marten's append")
        compare("a plain append")
        val appended = side.row(side.tables[0], jvm)!!
        assertTrue(appended.contains("\"mt_version\": 3") && appended.contains("\"version\": 0"), appended)

        // an append none of whose events a snapshot takes leaves that snapshot's row as it was
        side.jvmAppend(jvm, TripEnded(true))
        assertOk(side.dotnet("""{"op":"append","stream":${quoted(dotnet)},"events":[{"kind":"ended","paid":true}]}""").single(), "Marten's second append")
        compare("an append that ends the trip")
        if (!keyed) assertTrue(side.row("mt_doc_interoptripmeter", jvm)!!.contains("\"mt_version\": 3"), "the meter takes no event of the last save")

        // the runtime's own type name is the one column that differs
        val names = side.ds.connection.use { c ->
            c.prepareStatement("select mt_dotnet_type from ${side.tables[0]} where id = ?").use { s -> // sql-gate: a table name from this class's own list
                listOf(jvm, dotnet).map { stream ->
                    s.setObject(1, side.bound(stream))
                    s.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                }
            }
        }
        assertEquals(listOf(if (keyed) InteropKeyedTrip::class.java.name else InteropTrip::class.java.name,
            if (keyed) "MartenInterop.InteropKeyedTrip" else "MartenInterop.InteropTrip"), names)
    }

    // ------------------------------------------------------------ nothing to snapshot

    @ParameterizedTest(name = "string keys: {0}")
    @ValueSource(booleans = [false, true])
    fun a_stream_with_no_snapshot_has_none_for_either(keyed: Boolean) {
        val side = side(keyed)
        val stream = side.newStream()
        assertNull(side.jvmTrip(stream))
        assertNull(side.jvmTotal(stream))
        val snapshots = side.dotnetRead(stream)
        assertFalse(snapshots["trip"]["found"].asBoolean())
        assertFalse(snapshots["total"]["found"].asBoolean())
    }
}
