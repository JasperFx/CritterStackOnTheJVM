package net.jasperfx.interop

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/**
 * Event metadata both ways against released .NET Marten (#43), for each of the sixteen combinations of the four
 * settings (correlation id, causation id, headers, user name) and for both stream identities: thirty-two store
 * configurations, each in a schema .NET created.
 *
 * For each one: the JVM store's schema objects are what Marten created, the append function with its parameters
 * among them, and a schema the JVM applies passes Marten's own check; a stream written by Marten and the same stream
 * written by the JVM hold the same metadata columns, event by event; and each runtime reads the other's metadata.
 * A session carries a correlation id, a causation id, a user name and three headers, and the second event of each
 * stream carries its own of each, with an id and a timestamp of its own.
 *
 * The console runs as three processes for the thirty-two configurations (`batch`), not one per call.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventMetadataInteropTests {
    private companion object {
        const val SESSION = """"correlationId":"corr-s","causationId":"cause-s","userName":"user-s","headers":{"region":"eu","attempt":3,"urgent":true}"""
        const val OWN_TIMESTAMP = "2031-05-06T07:08:09.123456Z"

        /** The end of every string stream key of these tests: a key is a value, and is only ever bound. */
        const val QUOTED_SUFFIX = "-o'k"
    }

    private val file = "event-metadata-interop"

    /** One store configuration: a stream identity and a combination of the metadata settings. */
    inner class Config(val keyed: Boolean, val bits: Int) {
        val shape = EventOptionShapes.metadata(keyed, bits)
        val schema = InteropShapes.schemaFor(shape)
        val applied = InteropShapes.schemaFor(shape, "_jvm_apply")
        val correlation = bits and 1 != 0
        val causation = bits and 2 != 0
        val headers = bits and 4 != 0
        val userName = bits and 8 != 0

        /** The stream each runtime writes with the session's metadata, and the one each writes with none. */
        val dotnetStream = newStream()
        val jvmStream = newStream()
        val dotnetBare = newStream()
        val jvmBare = newStream()
        val dotnetOwnId: UUID = UUID.randomUUID()
        val jvmOwnId: UUID = UUID.randomUUID()

        lateinit var store: DocumentStore
        lateinit var dotnetWrites: List<JsonNode>
        lateinit var dotnetReads: List<JsonNode>
        lateinit var verdict: JsonNode

        private fun newStream(): String = if (keyed) "meta/" + UUID.randomUUID() + QUOTED_SUFFIX else UUID.randomUUID().toString()

        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)

        /** The four metadata columns of a stream's events, by version. */
        fun rows(stream: String): List<List<String?>> = rowsIn(
            schema,
            "select version::text, type, correlation_id, causation_id, user_name, headers::text, id::text, " +
                "to_char(timestamp at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') from mt_events where stream_id = ? order by version",
            bound(stream),
        )

        fun close() {
            if (::store.isInitialized) store.close()
        }

        override fun toString(): String = shape
    }

    private val all: List<Config> = listOf(false, true).flatMap { keyed -> (0..15).map { bits -> Config(keyed, bits) } }

    fun configs(): List<Config> = all

    private fun quoted(text: String): String = DotnetHarness.json.writeValueAsString(text)

    private fun steps(vararg steps: String): String = """{"steps":[${steps.joinToString(",")}]}"""

    @BeforeAll
    fun writeAndRead() {
        DotnetHarness.assumeAvailable()
        Results.line(file, "# Event metadata both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")

        // 1. Marten creates each schema and writes its two streams
        val first = DotnetHarness.batch(all.flatMap { c ->
            listOf(
                DotnetHarness.Call("create-schema", c.shape, c.schema),
                DotnetHarness.Call("event-calls", c.shape, c.schema, steps(
                    """{"op":"start","stream":${quoted(c.dotnetStream)},"aggregate":"none",$SESSION,"events":[""" +
                        """{"kind":"started","rider":"ann","seats":2},""" +
                        """{"kind":"leg","km":4,"own":{"id":"${c.dotnetOwnId}","timestamp":"$OWN_TIMESTAMP","correlationId":"corr-own",""" +
                        """"causationId":"cause-own","userName":"user-own","headers":{"leg":"north","attempt":7}}},""" +
                        """{"kind":"ended","paid":true}]}""",
                    """{"op":"start","stream":${quoted(c.dotnetBare)},"aggregate":"none","events":[{"kind":"started","rider":"bo","seats":1}]}""",
                )),
            )
        })
        all.forEachIndexed { i, c -> c.dotnetWrites = first[2 * i + 1]["steps"].items() }

        // 2. the JVM writes the same two streams into the schema Marten created, and applies its own schema beside it
        for (c in all) {
            c.store = JvmStoreSchema.storeFor(c.shape, c.schema, TestDataSource())
            c.store.lightweightSession().use { session ->
                session.correlationId = "corr-s"
                session.causationId = "cause-s"
                session.lastModifiedBy = "user-s"
                session.setHeader("region", "eu")
                session.setHeader("attempt", 3)
                session.setHeader("urgent", true)
                val events = arrayOf<Any>(TripStarted("ann", 2), TripLeg(4), TripEnded(true))
                val action = if (c.keyed) session.events.startStream(c.jvmStream, *events) else session.events.startStream(UUID.fromString(c.jvmStream), *events)
                action.events()[1].id(c.jvmOwnId).atTimestamp(Instant.parse(OWN_TIMESTAMP))
                    .correlationId("corr-own").causationId("cause-own").userName("user-own")
                    .withHeader("leg", "north").withHeader("attempt", 7)
                session.saveChanges()
            }
            c.store.lightweightSession().use { session ->
                if (c.keyed) session.events.startStream(c.jvmBare, TripStarted("bo", 1)) else session.events.startStream(UUID.fromString(c.jvmBare), TripStarted("bo", 1))
                session.saveChanges()
            }
            Db.connect().use { conn -> SchemaObjects.dropSchema(conn, c.applied) }
            JvmStoreSchema.storeFor(c.shape, c.applied).use { it.storage.applyAllConfiguredChangesToDatabase() }
        }

        // 3. Marten reads the JVM's streams, and checks the schema the JVM applied
        val second = DotnetHarness.batch(all.flatMap { c ->
            listOf(
                DotnetHarness.Call("event-calls", c.shape, c.schema, steps(
                    """{"op":"read","stream":${quoted(c.jvmStream)},"snapshots":[]}""",
                    """{"op":"read","stream":${quoted(c.jvmBare)},"snapshots":[]}""",
                )),
                DotnetHarness.Call("assert-schema", c.shape, c.applied),
            )
        })
        all.forEachIndexed { i, c ->
            c.dotnetReads = second[2 * i]["steps"].items()
            c.verdict = second[2 * i + 1]
        }
    }

    @AfterAll
    fun close() {
        for (c in all) c.close()
    }

    // ---------------------------------------------------------------- the schema

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `the JVM store's schema objects are what dotnet Marten created for these metadata settings`(c: Config) {
        val objects = JvmStoreSchema.objectsFor(c.shape, c.schema)
        Db.connect().use { conn ->
            val diff = SchemaDiff.of(conn, objects)
            assertTrue(diff.isEmpty) { "the JVM store's objects for '${c.shape}' against the schema .NET Marten created: $diff\n${diff.updateSql()}" }
            val created = SchemaSnapshot.read(conn, c.schema).names
            val known = objects.map { it.identifier.name.value }.toSet()
            assertEquals(emptyList<String>(), created.filter { it.substringAfter(' ') !in known }, "objects .NET Marten created that the JVM store does not define")
        }
        // the store's own path: its startup checks, the shared-database check among them, then its migration
        c.store.storage.assertDatabaseMatchesConfiguration()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `a schema the JVM store applies with these metadata settings passes dotnet Marten's own check`(c: Config) {
        assertEquals("None", c.verdict["difference"].asString()) {
            "Marten ${DotnetHarness.martenVersion} would change ${c.applied}, which the JVM store applied for '${c.shape}':\n" + c.verdict["updateSql"].asString()
        }
    }

    // ---------------------------------------------------------------- the rows

    /** What each event of the stream written with the session's metadata holds, where its setting is on. */
    private fun expected(c: Config, version: Int): List<String?> {
        val own = version == 2
        return listOf(
            if (c.correlation) (if (own) "corr-own" else "corr-s") else null,
            if (c.causation) (if (own) "cause-own" else "cause-s") else null,
            if (c.userName) (if (own) "user-own" else "user-s") else null,
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `both runtimes write the same metadata columns`(c: Config) {
        for (step in c.dotnetWrites) assertTrue(step["ok"].asBoolean(), "Marten's write: $step")
        val dotnet = c.rows(c.dotnetStream)
        val jvm = c.rows(c.jvmStream)
        assertEquals(3, dotnet.size)

        // version, type, correlation id, causation id, user name and headers: the same from either runtime
        assertEquals(dotnet.map { it.subList(0, 6) }, jvm.map { it.subList(0, 6) }, "the metadata columns of '${c.shape}'")
        for ((i, row) in jvm.withIndex()) {
            assertEquals(expected(c, i + 1), row.subList(2, 5), "event ${i + 1} of '${c.shape}'")
            if (!c.headers) assertNull(row[5], "no headers column is written with the setting off")
        }
        if (c.headers) {
            val third = DotnetHarness.json.readTree(jvm[2][5])
            assertEquals(setOf("region", "attempt", "urgent"), third.propertyNames().toSet())
            // the second event's own headers beside the session's; for a name both carry, the session's value
            val second = DotnetHarness.json.readTree(jvm[1][5])
            assertEquals("north", second["leg"].asString())
            assertEquals(3, second["attempt"].asInt())
            assertEquals("eu", second["region"].asString())
        }

        // the second event's own id and timestamp are the ones stored, by either runtime
        assertEquals(c.dotnetOwnId.toString(), dotnet[1][6])
        assertEquals(c.jvmOwnId.toString(), jvm[1][6])
        assertEquals(OWN_TIMESTAMP, dotnet[1][7], "Marten keeps an event's own timestamp")
        assertEquals(OWN_TIMESTAMP, jvm[1][7])

        // and a stream written with no metadata at all holds the same in both
        val dotnetBare = c.rows(c.dotnetBare).map { it.subList(0, 6) }
        assertEquals(dotnetBare, c.rows(c.jvmBare).map { it.subList(0, 6) }, "a stream with no metadata, '${c.shape}'")
        if (c.bits == 0 || c.bits == 15) {
            Results.line(file, "- `${c.shape}`: both runtimes wrote the same metadata columns; a session with no metadata leaves " +
                "(correlation_id, causation_id, user_name, headers) = ${dotnetBare.single().subList(2, 6)}.")
        }
    }

    // ---------------------------------------------------------------- reads

    private fun headerText(event: EventEnvelope<*>, name: String): String? = event.header(name)?.toString()

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `the JVM reads the metadata dotnet Marten wrote`(c: Config) {
        val events = c.store.querySession().use { session ->
            if (c.keyed) session.events.fetchStream(c.dotnetStream) else session.events.fetchStream(UUID.fromString(c.dotnetStream))
        }
        assertEquals(3, events.size)
        for ((i, event) in events.withIndex()) {
            assertEquals(expected(c, i + 1), listOf(event.correlationId(), event.causationId(), event.userName()), "event ${i + 1} of '${c.shape}'")
            assertEquals(if (c.headers) "eu" else null, headerText(event, "region"))
            assertEquals(if (c.headers) "3" else null, headerText(event, "attempt"))
            assertEquals(if (c.headers) "true" else null, headerText(event, "urgent"))
            assertEquals(if (c.headers && i == 1) "north" else null, headerText(event, "leg"))
        }
        assertEquals(c.dotnetOwnId, events[1].id())
        assertEquals(Instant.parse(OWN_TIMESTAMP), events[1].timestamp())

        val bare = c.store.querySession().use { session ->
            if (c.keyed) session.events.fetchStream(c.dotnetBare) else session.events.fetchStream(UUID.fromString(c.dotnetBare))
        }.single()
        assertEquals(listOf(null, null, null), listOf(bare.correlationId(), bare.causationId(), bare.userName()))
        assertNull(bare.header("region"))
    }

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `dotnet Marten reads the metadata the JVM wrote`(c: Config) {
        val (read, bare) = c.dotnetReads
        assertTrue(read["ok"].asBoolean(), "Marten's read of the JVM's stream: $read")
        val events = read["events"].items()
        assertEquals(3, events.size)
        for ((i, event) in events.withIndex()) {
            assertEquals(expected(c, i + 1), listOf(event.textOrNull("correlationId"), event.textOrNull("causationId"), event.textOrNull("userName")),
                "event ${i + 1} of '${c.shape}' as Marten read it")
            val headers = event["headers"]?.takeUnless { it.isNull }
            if (c.headers) {
                assertEquals("eu", headers!!["region"].asString())
                assertEquals(3, headers["attempt"].asInt())
                assertTrue(headers["urgent"].asBoolean())
                assertEquals(if (i == 1) "north" else null, headers.textOrNull("leg"))
            } else {
                assertTrue(headers == null || headers.isEmpty, "no headers with the setting off: $event")
            }
        }
        assertEquals(c.jvmOwnId.toString(), events[1]["id"].asString())
        assertEquals(Instant.parse(OWN_TIMESTAMP), Instant.parse(events[1]["timestamp"].asString()))
        assertEquals(3, read["log"]["Events"].asInt(), "and Marten folds the JVM's stream")

        assertTrue(bare["ok"].asBoolean(), "Marten's read of the JVM's stream with no metadata: $bare")
        val only = bare["events"].items().single()
        assertEquals(listOf(null, null, null), listOf(only.textOrNull("correlationId"), only.textOrNull("causationId"), only.textOrNull("userName")))
    }
}
