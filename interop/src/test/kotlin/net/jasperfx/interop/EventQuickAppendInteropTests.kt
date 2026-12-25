package net.jasperfx.interop

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.Tombstone
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * The `Quick` append mode and the exclusive lock on concurrent appends, both ways against released .NET Marten (#43):
 * eight store configurations (`Quick`, `Quick` with every metadata setting, the default mode with the exclusive
 * lock, `Quick` with the exclusive lock; each for Guid ids and for string keys), each in a schema .NET created.
 *
 * For each one: the JVM store's schema objects are what Marten created, the append function in the mode's form
 * among them, and a schema the JVM applies passes Marten's own check; a stream Marten starts and appends to and the
 * same stream from the JVM hold the same rows, column by column, where the column is not a time the server gave;
 * the timestamps follow one rule on both (a start keeps what the application set, an append under `Quick` carries
 * the server's time whatever the application set); each runtime reads the other's stream and appends to it. Then
 * the lock: an append by either runtime waits behind a key-share lock on its stream's row under the exclusive lock,
 * and does not under the default. Then a start that fails, on schemas of their own: the tombstones either runtime
 * writes for one are the same rows, and a start the server refuses behind it is filled by Marten and left as a gap
 * by the JVM, as under the default mode.
 *
 * The console runs the eight configurations in three processes (`batch`).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventQuickAppendInteropTests {
    private companion object {
        const val SESSION = """"correlationId":"corr-s","causationId":"cause-s","userName":"user-s","headers":{"region":"eu"}"""
        const val OWN_TIMESTAMP = "2031-05-06T07:08:09.123456Z"

        /** The end of every string stream key of these tests: a key is a value, and is only ever bound. */
        const val QUOTED_SUFFIX = "-o'k"
    }

    private val file = "event-quick-append-interop"
    private val begun: Instant = Instant.now()

    /** What a JVM store's observer is told about sequences nobody read. */
    class Unfilled : StoreObserver {
        val told = ConcurrentLinkedQueue<Pair<Int, String?>>()

        override fun eventSequencesUnfilled(events: Int, sqlState: String?) {
            told.add(events to sqlState)
        }
    }

    /** One store configuration: one of the four kinds of [EventOptionShapes.appendKinds] and a stream identity. */
    inner class Config(val kind: String, val keyed: Boolean, suffix: String = "") {
        val shape = EventOptionShapes.append(kind, keyed)
        val schema = InteropShapes.schemaFor(shape, suffix)
        val applied = InteropShapes.schemaFor(shape, "_jvm_apply")
        val quick = kind.startsWith("quick")
        val exclusive = kind.endsWith("exclusive-lock")
        val metadata = kind == EventOptionShapes.QUICK_METADATA
        val dotnetStream = newStream()
        val jvmStream = newStream()
        val unfilled = Unfilled()

        lateinit var store: DocumentStore
        lateinit var dotnetWrites: List<JsonNode>
        lateinit var dotnetReads: List<JsonNode>
        lateinit var verdict: JsonNode

        fun newStream(): String = if (keyed) "quick/" + UUID.randomUUID() + QUOTED_SUFFIX else UUID.randomUUID().toString()

        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)

        fun quoted(stream: String): String = DotnetHarness.json.writeValueAsString(stream)

        fun open(): DocumentStore {
            store = DocumentStore.forOptions(JvmStoreSchema.optionsFor(shape, schema, TestDataSource()).toBuilder().observer(unfilled).build())
            return store
        }

        fun dotnet(vararg steps: String): List<JsonNode> =
            DotnetHarness.run("event-calls", shape, schema, """{"steps":[${steps.joinToString(",")}]}""")["steps"].items()

        /** A stream's events by version: the columns both runtimes must agree on, then the class name and the time. */
        fun rows(stream: String): List<List<String?>> = rowsIn(
            schema,
            "select version::text, type, data::text, tenant_id, is_archived::text, correlation_id, causation_id, user_name, headers::text, " +
                "to_char(timestamp at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') from mt_events where stream_id = ? order by version",
            bound(stream),
        )

        /** Every column of a stream's row but its id and the two times of its writing, as JSON text. */
        fun streamRow(stream: String): String? =
            rowsIn(schema, "select (to_jsonb(s) - 'id' - 'timestamp' - 'created')::text from mt_streams s where id = ?", bound(stream)).singleOrNull()?.get(0)

        fun jvmStart(stream: String, vararg events: Any) = store.lightweightSession().use { session ->
            val action = if (keyed) session.events.startStream(InteropKeyedTrip::class.java, stream, *events)
            else session.events.startStream(InteropTrip::class.java, UUID.fromString(stream), *events)
            session.saveChanges()
            action
        }

        fun jvmAppend(stream: String, vararg events: Any): Long = store.lightweightSession().use { session ->
            val action = if (keyed) session.events.append(stream, *events) else session.events.append(UUID.fromString(stream), *events)
            session.saveChanges()
            action.events().last().version()
        }

        fun jvmEvents(stream: String) = store.querySession().use { session ->
            if (keyed) session.events.fetchStream(stream) else session.events.fetchStream(UUID.fromString(stream))
        }

        fun close() {
            if (::store.isInitialized) store.close()
        }

        override fun toString(): String = shape
    }

    private val all: List<Config> = EventOptionShapes.appendKinds.flatMap { kind -> listOf(Config(kind, false), Config(kind, true)) }
    private val failedStarts: List<Config> = listOf(Config(EventOptionShapes.QUICK, false, "_failed_start"), Config(EventOptionShapes.QUICK, true, "_failed_start"))

    fun configs(): List<Config> = all

    fun failedStarts(): List<Config> = failedStarts

    private fun steps(vararg steps: String): String = """{"steps":[${steps.joinToString(",")}]}"""

    @BeforeAll
    fun writeAndRead() {
        DotnetHarness.assumeAvailable()
        Results.line(file, "# The Quick append mode and the exclusive lock, both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")

        // 1. Marten creates each schema, starts its stream and appends to it; the second event of each call carries
        //    a timestamp of its own
        val first = DotnetHarness.batch(all.flatMap { c ->
            val session = if (c.metadata) "$SESSION," else ""
            listOf(
                DotnetHarness.Call("create-schema", c.shape, c.schema),
                DotnetHarness.Call("event-calls", c.shape, c.schema, steps(
                    """{"op":"start","stream":${c.quoted(c.dotnetStream)},"aggregate":"trip",$session"events":[""" +
                        """{"kind":"started","rider":"ann","seats":2},{"kind":"leg","km":4,"own":{"timestamp":"$OWN_TIMESTAMP"}},{"kind":"ended","paid":true}]}""",
                    """{"op":"append","stream":${c.quoted(c.dotnetStream)},$session"events":[""" +
                        """{"kind":"leg","km":6},{"kind":"leg","km":7,"own":{"timestamp":"$OWN_TIMESTAMP"}}]}""",
                )),
            )
        } + failedStarts.map { c -> DotnetHarness.Call("create-schema", c.shape, c.schema) })
        all.forEachIndexed { i, c -> c.dotnetWrites = first[2 * i + 1]["steps"].items() }

        // 2. the JVM writes the same stream into the schema Marten created, appends to Marten's, and applies its own
        //    schema beside it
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
            Db.connect().use { conn -> SchemaObjects.dropSchema(conn, c.applied) }
            JvmStoreSchema.storeFor(c.shape, c.applied).use { it.storage.applyAllConfiguredChangesToDatabase() }
        }

        // 3. Marten reads the JVM's stream and appends to it, and checks the schema the JVM applied
        val second = DotnetHarness.batch(all.flatMap { c ->
            listOf(
                DotnetHarness.Call("event-calls", c.shape, c.schema, steps(
                    """{"op":"read","stream":${c.quoted(c.jvmStream)},"snapshots":[],"log":false}""",
                    """{"op":"append","stream":${c.quoted(c.jvmStream)},"events":[{"kind":"leg","km":8}]}""",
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
        for (c in all + failedStarts) c.close()
    }

    // ---------------------------------------------------------------- the schema

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `the JVM store's schema objects are what dotnet Marten created for this append mode and lock`(c: Config) {
        val objects = JvmStoreSchema.objectsFor(c.shape, c.schema)
        Db.connect().use { conn ->
            val diff = SchemaDiff.of(conn, objects)
            assertTrue(diff.isEmpty) { "the JVM store's objects for ${c.shape} against the schema .NET Marten created: $diff\n${diff.updateSql()}" }
            val created = SchemaSnapshot.read(conn, c.schema).names
            val known = objects.map { it.identifier.name.value }.toSet()
            assertEquals(emptyList<String>(), created.filter { it.substringAfter(' ') !in known }, "objects .NET Marten created that the JVM store does not define")
        }
        c.store.storage.assertDatabaseMatchesConfiguration()

        // the function Marten created, as the catalog holds it: the mode in its parameters and the lock in its body
        val (arguments, definition) = rowsIn(c.schema,
            "select pg_get_function_identity_arguments(p.oid), pg_get_functiondef(p.oid) from pg_proc p join pg_namespace n on n.oid = p.pronamespace " +
                "where n.nspname = ? and p.proname = 'mt_quick_append_events'", c.schema).single()
        assertEquals(!c.quick, arguments!!.contains("timestamps timestamp with time zone[]"), "${c.shape}: $arguments")
        // the default mode's body reads the timestamp it was sent; the Quick mode's has none to read and writes now()
        assertEquals(!c.quick, definition!!.contains("timestamps[index]"), "${c.shape}: the server's time under Quick")
        assertEquals(!c.exclusive, definition.contains("for no key update"), "${c.shape}: the lock on the stream's row")
        Results.line(file, "- `${c.shape}`: Marten's `mt_quick_append_events($arguments)`, locking the stream's row " +
            "`${if (c.exclusive) "for update" else "for no key update"}`, is the JVM store's own.")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `a schema the JVM store applies for this append mode and lock passes dotnet Marten's own check`(c: Config) {
        assertEquals("None", c.verdict["difference"].asString()) {
            "Marten ${DotnetHarness.martenVersion} would change ${c.applied}, which the JVM store applied for ${c.shape}:\n" + c.verdict["updateSql"].asString()
        }
    }

    // ---------------------------------------------------------------- the rows

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `both runtimes write the same rows and stamp them by the same rule`(c: Config) {
        for (step in c.dotnetWrites) assertTrue(step["ok"].asBoolean(), "Marten's write: $step")
        // the first five events of each stream: the start and the append of the runtime that started it
        val dotnet = c.rows(c.dotnetStream).take(5)
        val jvm = c.rows(c.jvmStream).take(5)
        assertEquals(listOf("1", "2", "3", "4", "5"), dotnet.map { it[0] })

        // version, type, data, tenant, the archived flag and the four metadata columns: the same from either runtime
        assertEquals(dotnet.map { it.subList(0, 9) }, jvm.map { it.subList(0, 9) }, "the rows of ${c.shape}")
        if (c.metadata) {
            for (row in jvm) assertEquals(listOf("corr-s", "cause-s", "user-s"), row.subList(5, 8), "a start's insert and the function write the session's metadata: $row")
        }

        // the timestamps: one rule, on both
        for ((who, rows) in listOf("Marten" to dotnet, "the JVM" to jvm)) {
            val times = rows.map { Instant.parse(it[9]) }
            assertEquals(Instant.parse(OWN_TIMESTAMP), times[1], "$who, ${c.shape}: a start keeps the timestamp the application set")
            for (i in listOf(0, 2, 3)) {
                assertTrue(times[i].isAfter(begun.minusSeconds(300)) && times[i].isBefore(Instant.now().plusSeconds(300)), "$who, ${c.shape}: event ${i + 1} at ${times[i]}")
            }
            if (c.quick) {
                assertNotEquals(Instant.parse(OWN_TIMESTAMP), times[4], "$who, ${c.shape}: under Quick the server stamps an append whatever the application set")
                assertEquals(times[3], times[4], "$who, ${c.shape}: the events of one call of the function share the transaction's now()")
            } else {
                assertEquals(Instant.parse(OWN_TIMESTAMP), times[4], "$who, ${c.shape}: the default mode keeps the timestamp the application set on an append")
            }
        }

        // the stream's row: the type, the version and the tenant, the same from either runtime
        assertEquals(c.streamRow(c.dotnetStream)!!.replace("\"version\": 6", "\"version\": 5"), c.streamRow(c.jvmStream)!!.replace("\"version\": 6", "\"version\": 5"),
            "the row of mt_streams, ${c.shape}")
        assertTrue(c.streamRow(c.jvmStream)!!.contains(if (c.keyed) "interop_keyed_trip" else "interop_trip"), c.streamRow(c.jvmStream))
        if (!c.keyed) {
            Results.line(file, "- `${c.shape}`: the rows of a start and an append are the same from both runtimes; the timestamps of versions 1 to 5 as Marten " +
                "wrote them: ${dotnet.map { it[9] }}, and as the JVM did: ${jvm.map { it[9] }} (version 2 and version 5 were given `$OWN_TIMESTAMP`).")
        }
    }

    // ---------------------------------------------------------------- reads and appends, each over the other's

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `the JVM reads the stream dotnet Marten wrote and appends to it`(c: Config) {
        val events = c.jvmEvents(c.dotnetStream)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), events.take(5).map { it.version() })
        assertEquals(listOf(TripStarted("ann", 2), TripLeg(4), TripEnded(true), TripLeg(6), TripLeg(7)), events.take(5).map { it.data() })
        assertEquals(c.rows(c.dotnetStream).take(5).map { Instant.parse(it[9]) }, events.take(5).map { it.timestamp() })

        if (events.size == 5) assertEquals(6L, c.jvmAppend(c.dotnetStream, TripLeg(8)))
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), c.jvmEvents(c.dotnetStream).map { it.version() })
        assertTrue(c.streamRow(c.dotnetStream)!!.contains("\"version\": 6"), c.streamRow(c.dotnetStream))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `dotnet Marten reads the stream the JVM wrote and appends to it`(c: Config) {
        val (read, append) = c.dotnetReads
        assertTrue(read["ok"].asBoolean(), "Marten's read of the JVM's stream: $read")
        val events = read["events"].items()
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), events.map { it["version"].asLong() })
        assertEquals(listOf("trip_started", "trip_leg", "trip_ended", "trip_leg", "trip_leg"), events.map { it["eventTypeName"].asString() })
        assertEquals(Instant.parse(OWN_TIMESTAMP), Instant.parse(events[1]["timestamp"].asString()), "the start's own timestamp, as Marten reads it")
        assertEquals(5L, read["version"].asLong())

        assertTrue(append["ok"].asBoolean(), "Marten's append to the JVM's stream: $append")
        assertEquals(6L, append["events"].items().single()["version"].asLong())
        assertEquals("6", c.rows(c.jvmStream).last()[0])
    }

    // ---------------------------------------------------------------- the lock

    /** Waits until a backend of this database waits on a lock in a statement that names the configuration's schema. */
    private fun awaitBlockedWriter(c: Config, behind: CompletableFuture<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        while (true) {
            val waiting = rowsIn(c.schema,
                "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock' and position(? in query) > 0", c.schema).single()[0]!!.toLong()
            if (waiting > 0) return
            check(!behind.isDone) { "the append ended without waiting on the lock: ${runCatching { behind.get() }}" }
            check(System.nanoTime() < deadline) { "the append never waited on the stream's row" }
            Thread.sleep(50)
        }
    }

    /**
     * Runs [body] while another transaction holds a key-share lock on the stream's row, the lock an insert into a
     * table that references the row takes; [body] is handed the release of it.
     */
    private fun underKeyShareLock(c: Config, stream: String, body: (release: () -> Unit) -> Unit) {
        dataSourceIn(c.schema, maxPool = 1).use { ds ->
            ds.connection.use { holder ->
                holder.autoCommit = false
                holder.prepareStatement("select 1 from mt_streams where id = ? for key share").use { s ->
                    s.setObject(1, c.bound(stream))
                    s.executeQuery().use { rs -> check(rs.next()) { "the stream is not stored" } }
                }
                try {
                    body { holder.rollback() }
                } finally {
                    holder.rollback()
                }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `an append by either runtime waits behind a key share lock only under the exclusive lock`(c: Config) {
        val stream = c.newStream()
        c.jvmStart(stream, TripStarted("lock", 1))
        val dotnetStep = """{"op":"append","stream":${c.quoted(stream)},"events":[{"kind":"leg","km":21}]}"""

        if (c.exclusive) {
            underKeyShareLock(c, stream) { release ->
                val behind = CompletableFuture.supplyAsync { c.dotnet(dotnetStep).single() }
                awaitBlockedWriter(c, behind)
                assertFalse(behind.isDone, "Marten's append waits for the row")
                release()
                assertTrue(behind.get(120, TimeUnit.SECONDS)["ok"].asBoolean(), "and is stored once the lock is gone")
            }
            underKeyShareLock(c, stream) { release ->
                val behind = CompletableFuture.supplyAsync { c.jvmAppend(stream, TripLeg(22)) }
                awaitBlockedWriter(c, behind)
                assertFalse(behind.isDone, "the JVM's append waits for the row")
                release()
                assertEquals(3L, behind.get(120, TimeUnit.SECONDS))
            }
        } else {
            underKeyShareLock(c, stream) {
                assertTrue(c.dotnet(dotnetStep).single()["ok"].asBoolean(), "Marten's append does not wait: for no key update does not conflict with for key share")
                assertEquals(3L, c.jvmAppend(stream, TripLeg(22)), "and neither does the JVM's")
            }
        }
        assertEquals(listOf("1", "2", "3"), c.rows(stream).map { it[0] })
        if (!c.keyed) {
            Results.line(file, "- `${c.shape}`: with a key-share lock held on the stream's row, an append by Marten and one by the JVM " +
                (if (c.exclusive) "each wait until it is released (`for update`)." else "are both stored at once (`for no key update`)."))
        }
    }

    // ---------------------------------------------------------------- a start that fails

    /** `last_value` of the sequence, the highest `seq_id` and the number of events. */
    private fun sequence(c: Config): List<Long> =
        rowsIn(c.schema, "select (select last_value from mt_events_sequence), coalesce(max(seq_id), 0), count(*) from mt_events").single().map { it!!.toLong() }

    /** Every column of the tombstone events at [sequences] but the ones that differ row by row, as JSON text. */
    private fun tombstoneRows(c: Config, sequences: List<Long>): List<List<String?>> = rowsIn(c.schema,
        "select seq_id, version, (to_jsonb(e) - 'seq_id' - 'version' - 'stream_id' - 'id')::text from mt_events e where seq_id = any(?) order by seq_id", sequences.toLongArray())

    /**
     * A start under `Quick` is the stream's row and an insert per event, each handing its sequence back, so on
     * Marten a start that fails behind them is filled like any other failed save (measured: marten#5454). On the
     * JVM the rule of the default mode holds: tombstones for the numbers the session read, and none for a round
     * trip the server refused, whose answers the driver hands over none of.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("failedStarts")
    fun `a quick start that fails is filled by marten and by the jvm where it read the numbers and left as a gap where the server refused`(c: Config) {
        val stored = c.newStream()
        val startSteps = """"events":[{"kind":"started","rider":"ann"},{"kind":"leg","km":5}]"""

        // ---- Marten: a start, a start the server refuses behind it, and a start beside a start of a stored stream
        val marten = c.dotnet(
            """{"op":"start","stream":${c.quoted(stored)},"aggregate":"none",$startSteps}""",
            """{"op":"start-then-fail","stream":${c.quoted(c.newStream())},"then":"sql",$startSteps}""",
            """{"op":"start-then-fail","stream":${c.quoted(c.newStream())},"then":"start","second":${c.quoted(stored)},$startSteps}""")
        assertTrue(marten[0]["ok"].asBoolean(), "${marten[0]}")
        assertEquals("22012", marten[1]["sqlState"].asString(), "${marten[1]}")
        assertEquals("JasperFx.Events.ExistingStreamIdCollisionException", marten[2]["error"].asString(), "${marten[2]}")
        val martenSequences = (marten[1]["events"].items() + marten[2]["events"].items()).map { it["sequence"].asLong() }
        assertEquals(listOf(3L, 4L, 5L, 6L), martenSequences, "each insert of Marten's start handed its sequence back")
        assertEquals(listOf(6L, 6L, 6L), sequence(c), "Marten: two events, four tombstones, and nothing unfilled")

        // ---- the JVM, where the session read the numbers: the same tombstones
        var store = c.open()
        val jvmStored = c.newStream()
        c.jvmStart(jvmStored, TripStarted("ann", 1), TripLeg(5))
        val known = store.lightweightSession().use { session ->
            val stream = c.newStream()
            val action = if (c.keyed) session.events.startStream(stream, TripStarted("ann", 1), TripLeg(5))
            else session.events.startStream(UUID.fromString(stream), TripStarted("ann", 1), TripLeg(5))
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
            action.events().map { it.sequence() }
        }
        assertEquals(listOf(9L, 10L), known, "each insert of the JVM's start handed its sequence back")
        // the close waits for the tombstones
        store.close()
        store = c.open()
        val martenRows = tombstoneRows(c, martenSequences)
        val jvmRows = tombstoneRows(c, known)
        assertEquals(known, jvmRows.map { it[0]!!.toLong() }, "the JVM's tombstones are at the sequences its start drew")
        for (row in martenRows + jvmRows) assertEquals(row[0], row[1], "a tombstone's version is its sequence: $row")
        val rest = (martenRows + jvmRows).map { it[2] }.toSet()
        assertEquals(1, rest.size, "every other column of a tombstone is the same from either runtime: $rest")
        assertEquals(Tombstone.DOTNET_TYPE_NAME, DotnetHarness.json.readTree(rest.single())["mt_dotnet_type"].asString())
        assertEquals(listOf(10L, 10L, 10L), sequence(c))

        // ---- the JVM, where the server refused the round trip: the numbers are drawn and nothing holds them
        store.lightweightSession().use { session ->
            val stream = c.newStream()
            val action = if (c.keyed) session.events.startStream(stream, TripStarted("ann", 1), TripLeg(5))
            else session.events.startStream(UUID.fromString(stream), TripStarted("ann", 1), TripLeg(5))
            session.queueSqlCommand("select 1 / 0")
            assertThrows(CommandException::class.java) { session.saveChanges() }
            assertEquals(listOf(0L, 0L), action.events().map { it.sequence() }, "no answer of the round trip reached the session")
        }
        store.lightweightSession().use { session ->
            val stream = c.newStream()
            if (c.keyed) {
                session.events.startStream(stream, TripStarted("ann", 1), TripLeg(5))
                session.events.startStream(jvmStored, TripLeg(1))
            } else {
                session.events.startStream(UUID.fromString(stream), TripStarted("ann", 1), TripLeg(5))
                session.events.startStream(UUID.fromString(jvmStored), TripLeg(1))
            }
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }
        store.close()
        store = c.open()
        assertEquals(listOf(2 to "22012", 2 to "23505"), c.unfilled.told.toList(), "the observer is told of both")
        assertEquals(listOf(14L, 10L, 10L), sequence(c), "the JVM: 11 to 14 were drawn, and no row holds them")
        assertEquals(EventAppendMode.QUICK, store.options.events.appendMode)

        // ---- a start of a stored stream alone draws nothing, on both
        val collided = c.dotnet("""{"op":"start","stream":${c.quoted(stored)},"aggregate":"none",$startSteps}""").single()
        assertFalse(collided["ok"].asBoolean(), "$collided")
        store.lightweightSession().use { session ->
            if (c.keyed) session.events.startStream(jvmStored, TripLeg(1)) else session.events.startStream(UUID.fromString(jvmStored), TripLeg(1))
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }
        assertEquals(listOf(14L, 10L, 10L), sequence(c), "a collision alone draws no sequence on either runtime")

        // ---- Marten's next start is one past the gap
        val next = c.dotnet("""{"op":"start","stream":${c.quoted(c.newStream())},"aggregate":"none",$startSteps}""").single()
        assertEquals(listOf(15L, 16L), next["events"].items().map { it["sequence"].asLong() })
        Results.line(file, "")
        Results.line(file, "## A start that fails under Quick, `${c.shape}`")
        Results.line(file, "")
        Results.line(file, "- Marten ${DotnetHarness.martenVersion}: a start the server refuses behind it (`${marten[1]["error"].asString()}`, 22012) and a start beside a start " +
            "of a stored stream (`${marten[2]["error"].asString()}`) each leave two tombstones at the sequences the inserts returned: $martenSequences.")
        Results.line(file, "- the JVM: a start whose answers the session read is filled the same way ($known, the same row in every other column); the two " +
            "starts the server refused leave 11 to 14 unfilled, the observer told ${c.unfilled.told.toList()}; Marten's next start took 15 and 16.")
    }
}
