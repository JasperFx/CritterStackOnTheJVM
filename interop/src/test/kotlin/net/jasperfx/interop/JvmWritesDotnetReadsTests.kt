package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.QueryHandler
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/** The JVM twin of the console's `TaskSummary`: the aggregate type a stream is started for. Only its name is used here. */
class TaskSummary

/** An event only the JVM has a class for: no .NET shape registers its alias, `jvm_only_event`. */
data class JvmOnlyEvent(val x: Int)

/**
 * Check 3 of issue #24: the JVM writes, .NET Marten reads. A JVM store over the schema .NET created starts a stream
 * through `session.events` and stores a document in the same session, so one save is one composite; Marten 10 then
 * reads the stream, builds its aggregate live, and loads the document through its own session.
 *
 * The JVM's bodies are written by the store's serializer (#31) from the JVM twins of the fixtures, whose members
 * carry their .NET names with `@JsonProperty`: the .NET store reading them is on its default casing. The event
 * slice both ways for both stream identities, with the rows of the two runtimes compared column by column, is
 * `EventSliceInteropTests`; this class keeps the first harness's checks on the fixture of issue #24.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JvmWritesDotnetReadsTests {
    /** The store's clock, set by the test: an event's timestamp is the clock's at the save. */
    private class SetClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    private val shape = InteropShapes.DEFAULT
    private val schema = InteropShapes.schemaFor(shape, "_jvm_writes")
    private lateinit var store: DocumentStore
    private lateinit var ds: HikariDataSource
    private val json = DotnetHarness.json

    private val stream = UUID.randomUUID()
    private val user = UUID.randomUUID()
    private val firstCommit = OffsetDateTime.of(2026, 5, 6, 7, 8, 9, 123_456_000, ZoneOffset.UTC)
    private val secondCommit = firstCommit.plusSeconds(90)
    private val clock = SetClock(firstCommit.toInstant())
    private lateinit var firstSequences: List<Long>

    @BeforeAll
    fun theJvmWrites() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        store = JvmStoreSchema.storeFor(shape, schema, TestDataSource()) { options -> options.events { it.clock(clock) } }
        ds = dataSourceIn(schema)

        // one session, one save, one composite, one commit: a new stream with three events, and a document
        store.lightweightSession().use { session ->
            val started = session.events.startStream(TaskSummary::class.java, stream, FixtureData.started(), FixtureData.noted(1), FixtureData.noted(2))
            session.store(FixtureData.user(user))
            session.saveChanges()
            assertEquals(listOf(1L, 2L, 3L), started.events().map { it.version() })
            firstSequences = started.events().map { it.sequence() }
        }

        // a second commit on the same stream, at the version the first one left
        clock.now = secondCommit.toInstant()
        store.lightweightSession().use { session ->
            val completion = session.events.appendExpectingVersion(stream, 4L, FixtureData.completed())
            session.saveChanges()
            assertEquals(listOf(4L), completion.events().map { it.version() })
        }
    }

    @AfterAll
    fun close() {
        if (::store.isInitialized) store.close()
        if (::ds.isInitialized) ds.close()
    }

    private fun dotnetReads(streams: List<UUID> = listOf(stream), users: List<UUID> = listOf(user)): JsonNode =
        DotnetHarness.run("read", shape, schema, json.writeValueAsString(mapOf("streams" to streams.map { it.toString() }, "users" to users.map { it.toString() })))

    private fun <T> read(handler: QueryHandler<T>): T? = BatchedQuery(ds).let { batch -> batch.add(handler).also { batch.execute() }.get() }

    @Test
    fun `dotnet reads the stream the JVM appended`() {
        val read = dotnetReads()["streams"][0]
        assertEquals(4, read["version"].asInt())

        val events = read["events"].items()
        assertEquals(listOf("task_started", "task_noted", "task_noted", "task_completed"), events.map { it["eventTypeName"].asString() })
        assertEquals(listOf(1, 2, 3, 4), events.map { it["version"].asInt() })
        assertEquals(firstSequences, events.take(3).map { it["sequence"].asLong() }, "the sequences the store read from the function's answer")
        assertTrue(events.all { it["tenantId"].asString() == "*DEFAULT*" })

        // the alias is the cross-runtime key: .NET resolved its own CLR types from it, whatever mt_dotnet_type holds
        assertEquals("MartenInterop.TaskStarted", events[0]["clrType"].asString())
        assertEquals("MartenInterop.TaskCompleted", events[3]["clrType"].asString())
        val stored = read(StoredEvents(stream))!!
        assertEquals(TaskStarted::class.java.name, stored[0].dotnetType, "mt_dotnet_type holds the JVM class name, and .NET did not need it")
        // the stream's type is the alias .NET stores for StartStream<TaskSummary>
        assertEquals("task_summary", read(StoredStreamRow(stream))!!.type)

        // QuickWithServerTimestamps takes each event's timestamp from the caller: .NET reads the instants of the store's clock
        assertEquals(firstCommit.toInstant(), OffsetDateTime.parse(events[0]["timestamp"].asString()).toInstant())
        assertEquals(secondCommit.toInstant(), OffsetDateTime.parse(events[3]["timestamp"].asString()).toInstant())
    }

    @Test
    fun `dotnet deserializes the event bodies the JVM wrote`() {
        val started = dotnetReads()["streams"][0]["events"][0]["data"]
        assertEquals(StoredForm.TASK_ID, started["TaskId"].asString())
        assertEquals("High", started["Priority"].asString(), "the stored ordinal 2 became the enum member")
        assertTrue(started["Escalation"].isNull)
        assertEquals(9007199254740993L, started["Budget"].asLong())
        assertEquals("12.50", started["Estimate"].decimalValue().toPlainString())
        assertEquals(OffsetDateTime.parse("2026-03-04T05:06:07.123+02:00"), OffsetDateTime.parse(started["StartedAt"].asString()))
        assertEquals(listOf("jvm", "interop"), started["Labels"].items().map { it.asString() })
        assertEquals(3, started["Details"]["Counts"]["open"].asInt())
        assertEquals("first \"quoted\" note", started["Details"]["Notes"].asString())

        val completed = dotnetReads()["streams"][0]["events"][3]["data"]
        assertEquals("2026-03-09", completed["CompletedOn"].asString())
        assertEquals("1.02:03:04.0050000", completed["Elapsed"].asString())
        assertTrue(completed["OnTime"].asBoolean())
    }

    @Test
    fun `dotnet builds its aggregate live from the JVM's events`() {
        val summary = dotnetReads()["streams"][0]["summary"]
        assertEquals("Port the event store", summary["Title"].asString())
        assertEquals("High", summary["Priority"].asString())
        assertEquals(2, summary["Notes"].asInt())
        assertEquals(2, summary["LastNoteNumber"].asInt())
        assertTrue(summary["Completed"].asBoolean())
    }

    @Test
    fun `dotnet loads the document the JVM upserted`() {
        val read = dotnetReads()["users"][0]
        assertTrue(read["found"].asBoolean())
        val document = read["document"]
        assertEquals(user.toString(), document["Id"].asString())
        assertEquals("ada", document["UserName"].asString())
        assertEquals(36, document["Age"].asInt())
        assertEquals("Normal", document["Priority"].asString())
        assertEquals(listOf("admin", "ops"), document["Tags"].items().map { it.asString() })
        assertEquals("Austin", document["Address"]["City"].asString())
        assertEquals(OffsetDateTime.parse("2025-12-31T23:59:58+00:00"), OffsetDateTime.parse(document["Joined"].asString()))
        val (version, javaType) = read(StoredUserMetadata(user))!!
        assertNotNull(version, "the JVM store writes an mt_version")
        assertEquals(version.toString(), read["version"].asString(), "the mt_version the JVM wrote")
        assertEquals(InteropUser::class.java.name, javaType, "mt_dotnet_type holds the JVM class name, and .NET did not need it")
    }

    @Test
    fun `each side appends to a stream the other started, at the version the other left`() {
        val shared = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(shared, FixtureData.noted(1))
            session.saveChanges()
        }

        // .NET appends in its own default mode (the same function)
        val appended = DotnetHarness.run("append", shape, schema, """{"streams":["$shared"],"iterations":2,"numberFrom":2}""")
        assertEquals(2, appended["succeeded"].asInt()) { appended.toString() }
        assertEquals(3L, read(StoredStreamRow(shared))!!.version, "what .NET appended")

        // the JVM goes on from there, and a stale expected version is refused by the function itself (MT003): the
        // stream is at 3, and this append expects to leave it at 2
        store.lightweightSession().use { session ->
            session.events.appendExpectingVersion(shared, 2L, FixtureData.noted(9))
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        }

        store.lightweightSession().use { session ->
            val fourth = session.events.appendExpectingVersion(shared, 4L, FixtureData.noted(4))
            session.saveChanges()
            assertEquals(listOf(4L), fourth.events().map { it.version() })
        }

        val read = dotnetReads(streams = listOf(shared), users = emptyList())["streams"][0]
        assertEquals(listOf(1, 2, 3, 4), read["events"].items().map { it["data"]["Number"].asInt() })
        assertEquals(4, read["summary"]["Notes"].asInt())
    }

    @Test
    fun `dotnet cannot read an event whose alias it has no type for`() {
        val unknown = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(unknown, JvmOnlyEvent(1))
            session.saveChanges()
        }
        val stored = read(StoredEvents(unknown))!!.single()
        assertEquals("jvm_only_event" to JvmOnlyEvent::class.java.name, stored.type to stored.dotnetType)

        val read = dotnetReads(streams = listOf(unknown), users = emptyList())["streams"][0]
        assertNotNull(read["error"], "Marten refuses the stream: $read")
        assertEquals("JasperFx.Events.UnknownEventTypeException", read["error"].asString())
    }
}
