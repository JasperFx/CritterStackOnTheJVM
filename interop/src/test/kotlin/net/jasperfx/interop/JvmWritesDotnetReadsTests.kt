package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.marten.StreamVersion
import net.jasperfx.marten.UpsertDocument
import net.jasperfx.weasel.BatchExecutor
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.weasel.UnitOfWork
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Check 3 of issue #24: the JVM writes, .NET Marten reads. The JVM appends through Marten's real
 * `mt_quick_append_events` ([MartenQuickAppend], on weasel's unit of work) and upserts a document with the spike's
 * `UpsertDocument`, in one composite; Marten 10 then reads the stream, builds its aggregate live, and loads the
 * document through its own session.
 *
 * The JVM's bodies are written by the store's serializer (#31) from the JVM twins of the fixtures ([WrittenForm]),
 * whose members carry their .NET names with `@JsonProperty`: the .NET store reading them is on its default casing.
 * The append and the upsert are still the harness's stand-ins; the store's own operations, on later nodes, replace
 * them here.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JvmWritesDotnetReadsTests {
    private val shape = InteropShapes.DEFAULT
    private val schema = InteropShapes.schemaFor(shape, "_jvm_writes")
    private lateinit var ds: HikariDataSource
    private val json = DotnetHarness.json

    private val stream = UUID.randomUUID()
    private val user = UUID.randomUUID()
    private val userVersion = UUID.randomUUID()
    private val firstCommit = OffsetDateTime.of(2026, 5, 6, 7, 8, 9, 123_456_000, ZoneOffset.UTC)
    private val secondCommit = firstCommit.plusSeconds(90)
    private lateinit var firstSequences: LongArray

    @BeforeAll
    fun theJvmWrites() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", shape, schema)
        ds = dataSourceIn(schema)

        // one unit of work, one composite, one commit: a new stream with three events, and a document
        val uow = UnitOfWork()
        val append = MartenQuickAppend(uow, stream, "task_summary", listOf(
            NewEvent("task_started", TaskStarted::class.java.name, WrittenForm.TASK_STARTED),
            NewEvent("task_noted", TaskNoted::class.java.name, WrittenForm.taskNoted(1)),
            NewEvent("task_noted", TaskNoted::class.java.name, WrittenForm.taskNoted(2)),
        ), firstCommit, expectedVersion = 0)
        uow.add(append)
        uow.add(UpsertDocument(DbObjectName(schema, "mt_doc_interopuser"), user, WrittenForm.user(user), userVersion))
        BatchExecutor(ds).execute(uow)
        assertEquals(3L, append.version)
        firstSequences = append.sequences.copyOf()

        // a second commit on the same stream, at the version the first one left
        val second = UnitOfWork()
        val completion = MartenQuickAppend(second, stream, "task_summary",
            listOf(NewEvent("task_completed", TaskCompleted::class.java.name, WrittenForm.TASK_COMPLETED)), secondCommit, expectedVersion = 3)
        second.add(completion)
        BatchExecutor(ds).execute(second)
        assertEquals(4L, completion.version)
    }

    @AfterAll
    fun close() { if (::ds.isInitialized) ds.close() }

    private fun dotnetReads(streams: List<UUID> = listOf(stream), users: List<UUID> = listOf(user)): JsonNode =
        DotnetHarness.run("read", shape, schema, json.writeValueAsString(mapOf("streams" to streams.map { it.toString() }, "users" to users.map { it.toString() })))

    private fun streamVersion(id: UUID): Long? = BatchedQuery(ds).let { batch -> batch.add(StreamVersion(DbObjectName(schema, "mt_streams"), id)).also { batch.execute() }.get() }

    @Test
    fun `dotnet reads the stream the JVM appended`() {
        val read = dotnetReads()["streams"][0]
        assertEquals(4, read["version"].asInt())

        val events = read["events"].items()
        assertEquals(listOf("task_started", "task_noted", "task_noted", "task_completed"), events.map { it["eventTypeName"].asString() })
        assertEquals(listOf(1, 2, 3, 4), events.map { it["version"].asInt() })
        assertEquals(firstSequences.toList(), events.take(3).map { it["sequence"].asLong() }, "the sequences the function returned to the JVM")
        assertTrue(events.all { it["tenantId"].asString() == "*DEFAULT*" })

        // the alias is the cross-runtime key: .NET resolved its own CLR types from it, whatever mt_dotnet_type holds
        assertEquals("MartenInterop.TaskStarted", events[0]["clrType"].asString())
        assertEquals("MartenInterop.TaskCompleted", events[3]["clrType"].asString())
        val stored = BatchedQuery(ds).let { batch -> batch.add(StoredEvents(stream)).also { batch.execute() }.get()!! }
        assertEquals(TaskStarted::class.java.name, stored[0].dotnetType, "mt_dotnet_type holds the JVM class name, and .NET did not need it")

        // QuickWithServerTimestamps takes each event's timestamp from the caller: .NET reads the instants the JVM sent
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
        assertEquals(userVersion.toString(), read["version"].asString(), "the mt_version the JVM wrote")
    }

    @Test
    fun `each side appends to a stream the other started, at the version the other left`() {
        val shared = UUID.randomUUID()
        val start = UnitOfWork()
        start.add(MartenQuickAppend(start, shared, null, listOf(NewEvent("task_noted", TaskNoted::class.java.name, WrittenForm.taskNoted(1))), firstCommit, expectedVersion = 0))
        BatchExecutor(ds).execute(start)

        // .NET appends in its own default mode (the same function)
        val appended = DotnetHarness.run("append", shape, schema, """{"streams":["$shared"],"iterations":2,"numberFrom":2}""")
        assertEquals(2, appended["succeeded"].asInt()) { appended.toString() }
        assertEquals(3L, streamVersion(shared), "the spike's StreamVersion handler sees what .NET appended")

        // the JVM goes on from there, and a stale expected version is refused by the function itself (MT003)
        val stale = UnitOfWork()
        stale.add(MartenQuickAppend(stale, shared, null, listOf(NewEvent("task_noted", null, WrittenForm.taskNoted(9))), secondCommit, expectedVersion = 1))
        assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { BatchExecutor(ds).execute(stale) }

        val next = UnitOfWork()
        val fourth = MartenQuickAppend(next, shared, null, listOf(NewEvent("task_noted", null, WrittenForm.taskNoted(4))), secondCommit, expectedVersion = 3)
        next.add(fourth)
        BatchExecutor(ds).execute(next)
        assertEquals(4L, fourth.version)

        val read = dotnetReads(streams = listOf(shared), users = emptyList())["streams"][0]
        assertEquals(listOf(1, 2, 3, 4), read["events"].items().map { it["data"]["Number"].asInt() })
        assertEquals(4, read["summary"]["Notes"].asInt())
    }

    @Test
    fun `dotnet cannot read an event whose alias it has no type for`() {
        val unknown = UUID.randomUUID()
        val uow = UnitOfWork()
        uow.add(MartenQuickAppend(uow, unknown, null, listOf(NewEvent("jvm_only_event", "net.jasperfx.interop.JvmOnlyEvent", """{"x":1}""")), firstCommit, expectedVersion = 0))
        BatchExecutor(ds).execute(uow)

        val read = dotnetReads(streams = listOf(unknown), users = emptyList())["streams"][0]
        assertNotNull(read["error"], "Marten refuses the stream: $read")
        assertEquals("JasperFx.Events.UnknownEventTypeException", read["error"].asString())
    }
}
