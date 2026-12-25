package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.postgresql.util.PSQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finding of issue #24: can a JVM store, appending in the default mode (QuickWithServerTimestamps, through
 * `mt_quick_append_events`), run beside a .NET store in RICH append mode on one database?
 *
 * Measured in order, on one schema a Rich .NET store created, and written to
 * `build/spike-results/interop-rich-append.md`:
 *
 *  1. the schema a Rich store creates, and whether the JVM's call fits its `mt_quick_append_events`;
 *  2. what happens to the schema when the function is made the one the JVM needs, and what a Rich store's own
 *     migration then does about it;
 *  3. appends from both sides: taking turns on one stream, at once on separate streams, and at once on one stream.
 *
 * The JVM appends through a store with the default event settings that migrates nothing (`AutoCreate.NONE`), so
 * that it meets the function as it finds it. "The function is made the one the JVM needs" is done by a .NET store
 * with the default settings migrating the shared schema (the same DDL, since it is Marten's); what the JVM store's
 * own migration does to a function in another form, and what two stores with different settings do to each other,
 * is `SharedDatabaseCheckTests`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class RichAppendCoexistenceTests {
    private val schema = InteropShapes.schemaFor(InteropShapes.RICH, "_beside")
    private val file = "interop-rich-append"
    private lateinit var ds: HikariDataSource
    private lateinit var store: DocumentStore

    /** Attempts beyond the first that the JVM store made on its own (its retry policy), across every append here. */
    private val jvmRetries = AtomicInteger()

    private val countingRetries = object : StoreObserver {
        override fun committed(kind: CommandKind, attempts: Int, elapsedNanos: Long) { jvmRetries.addAndGet(maxOf(0, attempts - 1)) }
        override fun commandFailed(kind: CommandKind, attempts: Int, outcome: Outcome, failure: Throwable) { jvmRetries.addAndGet(maxOf(0, attempts - 1)) }
    }

    @BeforeAll
    fun aRichStoreCreatesTheSchema() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", InteropShapes.RICH, schema)
        ds = dataSourceIn(schema, maxPool = 8)
        store = JvmStoreSchema.storeFor(InteropShapes.DEFAULT, schema, TestDataSource()) { it.autoCreate(AutoCreate.NONE).observer(countingRetries) }
        val marten = DotnetHarness.martenVersion
        val postgres = postgresMajor()
        Results.line(file, "Measured against Marten $marten on PostgreSQL $postgres. The schema was created by a .NET store with `Events.AppendMode = Rich`.")
        Results.line(file, "")
    }

    @AfterAll
    fun close() {
        if (::store.isInitialized) store.close()
        if (::ds.isInitialized) ds.close()
    }

    private fun functionArguments(): String = Db.connect().use { conn ->
        conn.prepareStatement("select pg_get_function_identity_arguments(p.oid) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ? and p.proname = 'mt_quick_append_events'").use { ps ->
            ps.setString(1, schema)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }.joinToString(" | ")
        }
    }

    /**
     * One event appended through the JVM store, in a session and a save of its own. [expectedVersion] is the version
     * the stream is to be at before the append: 0 starts the stream, null appends whatever its version. Returns the
     * version the event was stored at.
     */
    private fun jvmAppend(stream: UUID, number: Int, expectedVersion: Long? = null): Long = store.lightweightSession().use { session ->
        val event = FixtureData.noted(number)
        val action = when (expectedVersion) {
            null -> session.events.append(stream, event)
            0L -> session.events.startStream(stream, event)
            else -> session.events.appendExpectingVersion(stream, expectedVersion + 1, event)
        }
        session.saveChanges()
        action.events().single().version()
    }

    private fun sqlStateOf(e: Throwable): String? = generateSequence(e) { it.cause }.filterIsInstance<PSQLException>().firstOrNull()?.sqlState

    private fun dotnetRichAppend(streams: List<UUID>, iterations: Int, numberFrom: Int = 1000) =
        DotnetHarness.start("append", InteropShapes.RICH, schema,
            DotnetHarness.json.writeValueAsString(mapOf("streams" to streams.map { it.toString() }, "iterations" to iterations, "numberFrom" to numberFrom)))

    /** `a`, `b`: names as inline code, for the findings file. */
    private fun code(items: List<String>): String = items.joinToString(", ") { "`" + it + "`" }

    private fun events(stream: UUID): List<StoredEvent> = BatchedQuery(ds).let { batch -> batch.add(StoredEvents(stream)).also { batch.execute() }.get()!! }
    private fun streamRow(stream: UUID): StoredStream = BatchedQuery(ds).let { batch -> batch.add(StoredStreamRow(stream)).also { batch.execute() }.get()!! }

    /** A stream is whole: versions 1..n with no gap or repeat, `mt_streams.version` = n, and seq_id rising with the version. */
    private fun assertWhole(stream: UUID, expectedEvents: Int) {
        val stored = events(stream)
        assertEquals((1..expectedEvents).map { it.toLong() }, stored.map { it.version }, "versions of $stream")
        assertEquals(expectedEvents.toLong(), streamRow(stream).version, "mt_streams.version of $stream")
        assertEquals(stored.map { it.sequence }.sorted(), stored.map { it.sequence }, "seq_id order of $stream")
    }

    @Test
    @Order(1)
    fun `1 - the append function a Rich store creates does not take the JVM's call`() {
        val arguments = functionArguments()
        Results.line(file, "1. A Rich store still creates `mt_quick_append_events`, in the form without `timestamps`: `($arguments)`.")
        assertTrue("timestamps" !in arguments, "a Rich store's function has no timestamps parameter: $arguments")

        val failure = runCatching { jvmAppend(UUID.randomUUID(), 1) }.exceptionOrNull()
        Results.line(file, "   The JVM's default-mode call, which sends `timestamps`, fails on it: ${failure?.let { it::class.simpleName }} SQLSTATE ${failure?.let(::sqlStateOf)} (undefined function).")
        assertEquals("42883", failure?.let(::sqlStateOf), "the JVM's call does not match the Rich store's function: $failure")

        val wanted = DotnetHarness.run("assert-schema", InteropShapes.DEFAULT, schema)["deltas"].items().map { it["name"].asString().substringAfter('.') + ": " + it["difference"].asString() }
        Results.line(file, "   A store with the default settings sees one difference in that schema: ${code(wanted)}.")
        assertEquals(listOf("mt_quick_append_events: Update"), wanted)
    }

    @Test
    @Order(2)
    fun `2 - the two stores disagree about the function, and each one's migration replaces the other's`() {
        // The default-mode store (the JVM store's stand-in) migrates the shared schema
        DotnetHarness.run("apply-schema", InteropShapes.DEFAULT, schema)
        val afterDefault = functionArguments()
        assertTrue("timestamps" in afterDefault, afterDefault)
        Results.line(file, "2. After a default-mode store migrates the schema, the function is replaced (one overload, not two): `($afterDefault)`.")

        // The Rich store now sees a difference, and its own migration would put its form back
        val richSees = DotnetHarness.run("assert-schema", InteropShapes.RICH, schema)["deltas"].items().map { it["name"].asString().substringAfter('.') + ": " + it["difference"].asString() }
        Results.line(file, "   The Rich store then sees: ${code(richSees)}.")
        assertEquals(listOf("mt_quick_append_events: Update"), richSees)

        DotnetHarness.run("apply-schema", InteropShapes.RICH, schema)
        val afterRich = functionArguments()
        Results.line(file, "   When the Rich store migrates (AutoCreate CreateOrUpdate or All), it replaces the function again: `($afterRich)`, and the JVM's call fails again.")
        assertTrue("timestamps" !in afterRich, afterRich)
        assertEquals("42883", runCatching { jvmAppend(UUID.randomUUID(), 1) }.exceptionOrNull()?.let(::sqlStateOf))

        // Leave the function in the JVM's form for the appends below: the Rich store runs with AutoCreate.None from here on
        DotnetHarness.run("apply-schema", InteropShapes.DEFAULT, schema)
        assertTrue("timestamps" in functionArguments())
    }

    @Test
    @Order(3)
    fun `3 - with the function in the JVM's form, the two stores take turns on one stream`() {
        val stream = UUID.randomUUID()
        assertEquals(1L, jvmAppend(stream, 1, expectedVersion = 0))
        assertEquals(1, dotnetRichAppend(listOf(stream), 1, numberFrom = 2).get()["succeeded"].asInt(), "a Rich append onto a stream the JVM started")
        assertEquals(3L, jvmAppend(stream, 3, expectedVersion = 2), "the JVM sees the version the Rich append left")
        assertEquals(1, dotnetRichAppend(listOf(stream), 1, numberFrom = 4).get()["succeeded"].asInt())
        assertWhole(stream, 4)

        val read = DotnetHarness.run("read", InteropShapes.RICH, schema, """{"streams":["$stream"],"users":[]}""")["streams"][0]
        assertEquals(listOf(1, 2, 3, 4), read["events"].items().map { it["data"]["Number"].asInt() }, "the Rich store reads both stores' events in order")
        assertEquals(4, read["summary"]["Notes"].asInt())
        Results.line(file, "3. Taking turns on one stream (JVM, Rich, JVM with expected version 2, Rich): versions 1 to 4, no gap; the Rich store reads all four and aggregates them. " +
            "The Rich store never calls the function, so its form does not matter to it.")
    }

    @Test
    @Order(4)
    fun `4 - at once on separate streams, every append of both stores succeeds`() {
        val richStream = UUID.randomUUID()
        val jvmStream = UUID.randomUUID()
        val rich = dotnetRichAppend(listOf(richStream), 150)
        var jvmAppends = 0
        val jvmFailures = ArrayList<String>()
        while (!rich.isDone) {
            runCatching { jvmAppend(jvmStream, ++jvmAppends) }.onFailure { jvmFailures += "${it::class.simpleName} ${sqlStateOf(it)}"; jvmAppends-- }
        }
        val answer = rich.get()
        assertEquals(150, answer["succeeded"].asInt()) { answer.toString() }
        assertEquals(emptyList<String>(), jvmFailures)
        assertWhole(richStream, 150)
        assertWhole(jvmStream, jvmAppends)
        // one sequence serves both stores: no seq_id is handed out twice
        val sequences = events(richStream).map { it.sequence } + events(jvmStream).map { it.sequence }
        assertEquals(sequences.size, sequences.toSet().size)
        Results.line(file, "4. At once on separate streams: 150 Rich appends and $jvmAppends JVM appends, none failed; both streams whole, no `seq_id` handed out twice.")
    }

    @Test
    @Order(5)
    fun `5 - at once on one stream, a loser fails cleanly and the stream stays whole`() {
        val stream = UUID.randomUUID()
        jvmAppend(stream, 0, expectedVersion = 0)
        jvmRetries.set(0)
        val rich = dotnetRichAppend(listOf(stream), 300)
        var jvmSucceeded = 0
        val jvmFailures = HashMap<String, Int>()
        while (!rich.isDone) {
            runCatching { jvmAppend(stream, 5000 + jvmSucceeded) }
                .onSuccess { jvmSucceeded++ }
                .onFailure { jvmFailures.merge("${it::class.simpleName} SQLSTATE ${sqlStateOf(it)}", 1, Int::plus) }
            // paced, so that the Rich store's read-then-insert gets a turn: a JVM appending flat out wins every race
            Thread.sleep(4)
        }
        val answer = rich.get()
        val richSucceeded = answer["succeeded"].asInt()
        val richFailures = answer["failures"].items().groupingBy { it["exception"].asString().substringAfterLast('.') + " SQLSTATE " + (it["sqlState"]?.takeIf { s -> !s.isNull }?.asString() ?: "none") }.eachCount()

        // whoever lost, the stream is whole: every success is one version, nothing lost, nothing doubled
        assertWhole(stream, 1 + jvmSucceeded + richSucceeded)
        assertEquals(300, richSucceeded + answer["failed"].asInt())

        val total = 1 + jvmSucceeded + richSucceeded
        val jvmAttempts = jvmSucceeded + jvmFailures.values.sum()
        val richFailed = if (richFailures.isEmpty()) "" else " and the rest failed as " + richFailures.entries.joinToString { it.value.toString() + " x " + it.key }
        val jvmFailed = if (jvmFailures.isEmpty()) "" else " and the rest failed as " + jvmFailures.entries.joinToString { it.value.toString() + " x " + it.key }
        Results.line(file, "5. At once on ONE stream, neither application retrying, the JVM pausing 4 ms between appends: the Rich store made 300 attempts, $richSucceeded succeeded$richFailed; " +
            "the JVM made $jvmAttempts attempts, $jvmSucceeded succeeded$jvmFailed (${jvmRetries.get()} attempts were re-run by the retry policy of the JVM store). " +
            "The stream is whole afterwards: versions 1 to $total, `mt_streams.version` equal to the last, every success stored once.")

        // Every failure on either side is a concurrency failure, never a corrupt stream: a duplicate version (23505,
        // which Marten reports as EventStreamUnexpectedMaxEventIdException), a deadlock (40P01) or a serialization failure
        val known = setOf("23505", "40P01", "40001", "MT003")
        assertTrue(jvmFailures.keys.all { k -> known.any { it in k } }, "the JVM's failures are concurrency failures: $jvmFailures")
        assertTrue(richFailures.keys.all { k -> "EventStreamUnexpectedMaxEventIdException" in k || known.any { it in k } }, "the Rich store's failures are concurrency failures: $richFailures")
        // How many each side wins depends on timing and is recorded, not asserted (test 3 proves each can append after the other)
        assertTrue(jvmSucceeded > 0, "the JVM got appends in: $jvmSucceeded")
    }
}
