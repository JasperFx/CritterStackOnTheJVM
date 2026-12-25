package net.jasperfx.interop

import net.jasperfx.events.Event
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.migrations.DatabaseValidationException
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Event type names both ways against released .NET Marten (#43), for each way a type gets its name: the classic
 * style with names mapped by hand (a name given, a suffix and a schema version, each over the type's own name and
 * over a name given), the smarter style with a type registered before the style is set, and the full style, under
 * which the JVM maps each shared type to its .NET full name.
 *
 * For each: both runtimes store the same `type` for the same event, the JVM reads each event Marten wrote as its own
 * class, and Marten reads each event the JVM wrote as its own type.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventNamingInteropTests {
    private val file = "event-naming-interop"

    /** The events of every stream, in order, as the JVM's objects and as the console's kinds. */
    private val events: List<Any> = listOf(
        TripStarted("ann", 1), CargoEvents.Loaded(3), CargoEvents.Unloaded(2), CargoWeighed(40), CargoSealed("s-1"),
        CargoInspected(true), CargoCleared("oslo"), CargoReleased("ann"),
    )
    private val kinds = """[{"kind":"started","rider":"ann","seats":1},{"kind":"loaded","value":3},{"kind":"unloaded","value":2},""" +
        """{"kind":"weighed","value":40},{"kind":"sealed","value":"s-1"},{"kind":"inspected","value":true},""" +
        """{"kind":"cleared","value":"oslo"},{"kind":"released","value":"ann"}]"""
    private val clrTypes = listOf(
        "MartenInterop.TripStarted", "MartenInterop.CargoEvents+Loaded", "MartenInterop.CargoEvents+Unloaded", "MartenInterop.CargoWeighed",
        "MartenInterop.CargoSealed", "MartenInterop.CargoInspected", "MartenInterop.CargoCleared", "MartenInterop.CargoReleased",
    )

    inner class Naming(val shape: String, val names: List<String>) {
        val schema = InteropShapes.schemaFor(shape)
        val dotnetStream: UUID = UUID.randomUUID()
        val jvmStream: UUID = UUID.randomUUID()
        lateinit var store: DocumentStore
        lateinit var steps: List<JsonNode>

        fun types(stream: UUID): List<String?> =
            rowsIn(schema, "select type from mt_events where stream_id = ? order by version", stream).map { it[0] }

        fun close() {
            if (::store.isInitialized) store.close()
        }

        override fun toString(): String = shape
    }

    private val all = listOf(
        Naming(EventOptionShapes.NAMES_MAPPED, listOf(
            "trip_started", "loaded", "unloaded", "cargo_on_scale", "cargo_sealed_legacy", "inspection_eu", "cargo_cleared_v2", "release_v3")),
        // one nested type was registered before the style was set, and keeps its classic name in both runtimes
        Naming(EventOptionShapes.NAMES_SMARTER, listOf(
            "trip_started", "cargo_events.loaded", "unloaded", "cargo_weighed", "cargo_sealed", "cargo_inspected", "cargo_cleared", "cargo_released")),
        Naming(EventOptionShapes.NAMES_FULL, listOf(
            "MartenInterop.TripStarted", "MartenInterop.CargoEvents.Loaded", "MartenInterop.CargoEvents.Unloaded", "MartenInterop.CargoWeighed",
            "MartenInterop.CargoSealed", "MartenInterop.CargoInspected", "MartenInterop.CargoCleared", "MartenInterop.CargoReleased")),
    )

    fun namings(): List<Naming> = all

    @BeforeAll
    fun writeAndRead() {
        DotnetHarness.assumeAvailable()
        Results.line(file, "# Event type names both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
        for (n in all) {
            DotnetHarness.run("create-schema", n.shape, n.schema)
            n.store = JvmStoreSchema.storeFor(n.shape, n.schema, TestDataSource())
            n.store.lightweightSession().use { session ->
                session.events.startStream(n.jvmStream, events)
                session.saveChanges()
            }
            n.steps = DotnetHarness.run("event-calls", n.shape, n.schema, """{"steps":[""" +
                """{"op":"start","stream":"${n.dotnetStream}","aggregate":"none","events":$kinds},""" +
                """{"op":"read","stream":"${n.jvmStream}","snapshots":[],"log":false},""" +
                """{"op":"read","stream":"${n.dotnetStream}","snapshots":[],"log":false}]}""")["steps"].items()
        }
    }

    @AfterAll
    fun close() {
        for (n in all) n.close()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("namings")
    fun `both runtimes store an event under the same type name`(n: Naming) {
        assertTrue(n.steps[0]["ok"].asBoolean(), "the start by Marten: " + n.steps[0])
        assertEquals(n.names, n.types(n.dotnetStream), "the names Marten stored")
        assertEquals(n.names, n.types(n.jvmStream), "the names the JVM stored")
        Results.line(file, "- `${n.shape}`: both runtimes stored ${n.names}.")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("namings")
    fun `the JVM reads each event dotnet Marten wrote as its own class`(n: Naming) {
        val read = n.store.querySession().use { it.events.fetchStream(n.dotnetStream) }
        assertEquals(events, read.map { it.data() })
        assertEquals(n.names, read.map { it.eventTypeName() })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("namings")
    fun `dotnet Marten reads each event the JVM wrote as its own type`(n: Naming) {
        val read = n.steps[1]
        assertTrue(read["ok"].asBoolean(), "the read by Marten of the stream the JVM wrote: $read")
        val stored = read["events"].items()
        assertEquals(clrTypes, stored.map { it["clrType"].asString() })
        assertEquals(n.names, stored.map { it["eventTypeName"].asString() })
        assertEquals(3, stored[1]["data"]["Crates"].asInt())
        assertEquals(2, stored[2]["data"]["Crates"].asInt())
        assertEquals(40, stored[3]["data"]["Kilograms"].asInt())
        assertEquals("s-1", stored[4]["data"]["Seal"].asString())
        assertTrue(stored[5]["data"]["Passed"].asBoolean())
        assertEquals("oslo", stored[6]["data"]["Port"].asString())
        assertEquals("ann", stored[7]["data"]["To"].asString())

        // and its own, for the record
        assertEquals(clrTypes, n.steps[2]["events"].items().map { it["clrType"].asString() })
    }
}

/**
 * The indexes on the event tables both ways against released .NET Marten (#43): the unique index on the event id
 * refuses a second event of one id whichever runtime wrote the first, and an index made outside every store is left
 * alone by the migration of both when the store names it with `ignoreIndex`, and dropped by both when it does not.
 * (The parity of the two optional indexes themselves is `SchemaParityTests`, on the shape `event-slice-live-indexes`.)
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventIndexInteropTests {
    private val file = "event-index-interop"
    private val uniqueSchema = InteropShapes.schemaFor(EventOptionShapes.INDEXES, "_both_ways")
    private val ignoredSchema = InteropShapes.schemaFor(EventOptionShapes.IGNORED_INDEX)
    private lateinit var unique: DocumentStore

    @BeforeAll
    fun createSchemas() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", EventOptionShapes.INDEXES, uniqueSchema)
        DotnetHarness.run("create-schema", EventOptionShapes.IGNORED_INDEX, ignoredSchema)
        unique = JvmStoreSchema.storeFor(EventOptionShapes.INDEXES, uniqueSchema, TestDataSource())
        Results.line(file, "# The indexes on the event tables with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")
    }

    @AfterAll
    fun close() {
        if (::unique.isInitialized) unique.close()
    }

    private fun dotnetStart(stream: UUID, eventId: UUID): JsonNode =
        DotnetHarness.run("event-calls", EventOptionShapes.INDEXES, uniqueSchema, """{"steps":[{"op":"start","stream":"$stream","aggregate":"none",""" +
            """"events":[{"kind":"leg","km":1,"own":{"id":"$eventId"}}]}]}""")["steps"].items().single()

    private fun streamCount(stream: UUID): String? = rowsIn(uniqueSchema, "select count(*)::text from mt_streams where id = ?", stream).single()[0]

    @Test
    fun `the unique index on the event id refuses a second event of one id from either runtime`() {
        // the JVM first, Marten second
        val jvmFirst = UUID.randomUUID()
        unique.lightweightSession().use { session ->
            session.events.startStream(UUID.randomUUID(), Event.of(TripLeg(1)).id(jvmFirst))
            session.saveChanges()
        }
        val refusedStream = UUID.randomUUID()
        val refused = dotnetStart(refusedStream, jvmFirst)
        assertFalse(refused["ok"].asBoolean(), "Marten stored a second event of the id the JVM used: $refused")
        assertEquals("23505", refused["sqlState"].asString(), refused.toString())
        assertTrue(refused["message"].asString().contains("idx_mt_events_event_id"), refused.toString())
        assertEquals("0", streamCount(refusedStream), "nothing of the refused start is stored")

        // Marten first, the JVM second
        val dotnetFirst = UUID.randomUUID()
        val stored = dotnetStart(UUID.randomUUID(), dotnetFirst)
        assertTrue(stored["ok"].asBoolean(), stored.toString())
        val jvmStream = UUID.randomUUID()
        val thrown = unique.lightweightSession().use { session ->
            session.events.startStream(jvmStream, Event.of(TripLeg(1)).id(dotnetFirst))
            assertThrows(Exception::class.java) { session.saveChanges() }
        }
        val chain = generateSequence<Throwable>(thrown) { it.cause }.toList()
        assertTrue(chain.any { it.message.orEmpty().contains("idx_mt_events_event_id") }, thrown.toString())
        assertEquals("0", streamCount(jvmStream), "nothing of the refused start is stored")

        Results.line(file, "- A second event of one id under the unique index: Marten raises `${refused["error"].asString()}` (SQLSTATE 23505 on " +
            "`idx_mt_events_event_id`), the JVM `${thrown.javaClass.name}`. Neither stores anything of the refused save.")
    }

    @Test
    fun `an index made outside the stores is left alone by both when it is ignored and dropped by both when it is not`() {
        runIn(ignoredSchema, "create index idx_mt_events_outside_headers on mt_events using gin (headers)")

        // named with ignoreIndex: neither runtime's migration sees anything to change
        val ignoring = DotnetHarness.run("assert-schema", EventOptionShapes.IGNORED_INDEX, ignoredSchema)
        assertEquals("None", ignoring["difference"].asString(), ignoring["updateSql"].asString())
        JvmStoreSchema.storeFor(EventOptionShapes.IGNORED_INDEX, ignoredSchema).use { it.storage.assertDatabaseMatchesConfiguration() }

        // the same schema under the same events with no index ignored: both would drop it
        val dropping = DotnetHarness.run("assert-schema", InteropShapes.EVENT_SLICE_LIVE, ignoredSchema)
        assertNotEquals("None", dropping["difference"].asString())
        assertTrue(dropping["updateSql"].asString().contains(EventOptionShapes.OUTSIDE_INDEX), dropping["updateSql"].asString())
        val validation = assertThrows(DatabaseValidationException::class.java) {
            JvmStoreSchema.storeFor(InteropShapes.EVENT_SLICE_LIVE, ignoredSchema).use { it.storage.assertDatabaseMatchesConfiguration() }
        }
        assertTrue(validation.message.orEmpty().contains(EventOptionShapes.OUTSIDE_INDEX), validation.message)

        Results.line(file, "- An index made outside the stores on `mt_events`: with `IgnoreIndex` / `ignoreIndex` neither migration changes " +
            "anything; without it Marten's migration is `${dropping["difference"].asString()}` and both would drop the index.")
    }
}
