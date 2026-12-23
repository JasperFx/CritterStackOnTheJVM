package net.jasperfx.interop

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.EventRegistry
import net.jasperfx.marten.LoadJson
import net.jasperfx.marten.StreamVersion
import net.jasperfx.marten.testing.JsonShape
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.QueryHandler
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Check 2 of issue #24: .NET Marten writes, the JVM reads. Marten 10 writes the fixture streams and a document
 * through its own session; the JVM reads the rows through weasel's batched query (and the spike's own query handlers,
 * `StreamVersion` and `LoadJson`, unchanged) and holds them against what it expects: the event type aliases the JVM's
 * `EventRegistry` computes, the metadata columns, the JSON shapes and the enum storage.
 *
 * JSON is compared as trees, and bound to the JVM twins of the fixtures with the store's serializer (#31). The .NET
 * store here is on Marten's default casing (`TaskId`), which no JVM setting stores, so the twins name every member
 * with `@JsonProperty`. The fixture of every supported member type, under pairs of settings that need no annotation
 * on a member, is `MemberTypeRoundTripTests`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DotnetWritesJvmReadsTests {
    private val schema = InteropShapes.schemaFor(InteropShapes.DEFAULT, "_dotnet_writes")
    private val metadataSchema = InteropShapes.schemaFor(InteropShapes.METADATA, "_dotnet_writes")
    private lateinit var ds: HikariDataSource
    private lateinit var metadataDs: HikariDataSource
    private lateinit var taskStream: UUID
    private lateinit var oddNamesStream: UUID
    private lateinit var user: UUID
    private lateinit var metadataTaskStream: UUID
    private val json = DotnetHarness.json

    @BeforeAll
    fun dotnetWrites() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", InteropShapes.DEFAULT, schema)
        val written = DotnetHarness.run("write-fixtures", InteropShapes.DEFAULT, schema)
        taskStream = UUID.fromString(written["taskStream"].asString())
        oddNamesStream = UUID.fromString(written["oddNamesStream"].asString())
        user = UUID.fromString(written["user"].asString())
        ds = dataSourceIn(schema)

        DotnetHarness.run("create-schema", InteropShapes.METADATA, metadataSchema)
        metadataTaskStream = UUID.fromString(DotnetHarness.run("write-fixtures", InteropShapes.METADATA, metadataSchema)["taskStream"].asString())
        metadataDs = dataSourceIn(metadataSchema)
    }

    @AfterAll
    fun close() {
        if (::ds.isInitialized) ds.close()
        if (::metadataDs.isInitialized) metadataDs.close()
    }

    private fun <T> read(handler: QueryHandler<T>, from: HikariDataSource = ds): T? {
        val batch = BatchedQuery(from)
        val result = batch.add(handler)
        batch.execute()
        return result.get()
    }

    private fun tree(text: String): JsonNode = json.readTree(text)

    @Test
    fun `the event type aliases dotnet stored are the ones the JVM computes for classes of the same name`() {
        val registry = EventRegistry()
        val task = read(StoredEvents(taskStream))!!
        val odd = read(StoredEvents(oddNamesStream))!!

        assertEquals(listOf("task_started", "task_noted", "task_noted", "task_completed"), task.map { it.type })
        assertEquals(registry.eventMappingFor(TaskStarted::class.java).alias(), task[0].type)
        assertEquals(registry.eventMappingFor(TaskNoted::class.java).alias(), task[1].type)
        assertEquals(registry.eventMappingFor(TaskCompleted::class.java).alias(), task[3].type)

        // a run of capitals, and a nested type: Marten stores the snake-cased SIMPLE name for both
        assertEquals(listOf("http_request_logged", "dispatched"), odd.map { it.type })
        assertEquals(registry.eventMappingFor(HTTPRequestLogged::class.java).alias(), odd[0].type)
        assertEquals(registry.eventMappingFor(Shipment.Dispatched::class.java).alias(), odd[1].type)
    }

    @Test
    fun `the metadata columns of the events dotnet appended`() {
        val events = read(StoredEvents(taskStream))!!
        assertEquals(listOf(1L, 2L, 3L, 4L), events.map { it.version })
        assertEquals(events.map { it.sequence }.sorted(), events.map { it.sequence }, "seq_id rises with the version")
        assertEquals(events.size, events.map { it.id }.toSet().size, "every event has its own id")
        assertTrue(events.all { it.tenantId == "*DEFAULT*" }, "single tenancy stores the default tenant id")
        assertTrue(events.none { it.isArchived })

        // mt_dotnet_type is the CLR name and its assembly; a nested type keeps the CLR's '+'
        assertEquals("MartenInterop.TaskStarted, MartenInterop", events[0].dotnetType)
        assertEquals("MartenInterop.Shipment+Dispatched, MartenInterop", read(StoredEvents(oddNamesStream))!![1].dotnetType)

        // one commit, one timestamp; the second commit's is later
        val now = OffsetDateTime.now()
        assertEquals(1, events.take(3).map { it.timestamp.toInstant() }.toSet().size, "the three events of the first commit share a timestamp")
        assertFalse(events[3].timestamp.toInstant().isBefore(events[0].timestamp.toInstant()))
        assertTrue(Duration.between(events[0].timestamp.toInstant(), now.toInstant()).abs() < Duration.ofMinutes(5), "timestamps are instants, read back with their offset")

        // the optional metadata columns exist in the default shape and stay null
        assertTrue(events.all { it.correlationId == null && it.causationId == null && it.headers == null && it.userName == null })
    }

    @Test
    fun `the stream rows dotnet wrote`() {
        // the spike's own query handler, unchanged, reads Marten's real mt_streams
        assertEquals(4L, read(StreamVersion(DbObjectName(schema, "mt_streams"), taskStream)))
        assertEquals(2L, read(StreamVersion(DbObjectName(schema, "mt_streams"), oddNamesStream)))

        val typed = read(StoredStreamRow(taskStream))!!
        // StartStream<TaskSummary>: the aggregate's alias. EXTENSION POINT (issue #24): the JVM registry's aliasFor is
        // the store's to supply (it throws in jasperfx's base class), so this value is pinned here for the node
        // store-options-and-schema, which then asserts its own alias for a TaskSummary class against it.
        assertEquals("task_summary", typed.type)
        assertEquals(4L, typed.version)
        assertEquals("*DEFAULT*", typed.tenantId)
        assertFalse(typed.isArchived)

        assertNull(read(StoredStreamRow(oddNamesStream))!!.type, "an untyped StartStream stores no stream type")
    }

    @Test
    fun `the JSON shape of an event dotnet stored`() {
        val events = read(StoredEvents(taskStream))!!
        assertEquals(tree(StoredForm.TASK_STARTED), tree(events[0].data))
        assertEquals(tree(StoredForm.taskNoted(1)), tree(events[1].data))
        assertEquals(tree(StoredForm.taskNoted(2)), tree(events[2].data))
        assertEquals(tree(StoredForm.TASK_COMPLETED), tree(events[3].data))

        val started = tree(events[0].data)
        // member names exactly as declared in C#: no camel casing
        assertTrue(started.has("TaskId") && !started.has("taskId"))
        // a long beyond 2^53 is a JSON number, exact
        assertEquals(9007199254740993L, started["Budget"].asLong())
        // a decimal keeps its scale; a null member is written out
        assertEquals("12.50", started["Estimate"].decimalValue().toPlainString())
        assertTrue(started.has("Escalation") && started["Escalation"].isNull)
        // DateTimeOffset keeps its offset, with as many fraction digits as it needs
        assertEquals("2026-03-04T05:06:07.123+02:00", started["StartedAt"].asString())
    }

    @Test
    fun `the JVM binds the events dotnet stored to its own classes`() {
        val events = read(StoredEvents(taskStream))!!
        val serializer = WrittenForm.serializer
        assertEquals(FixtureData.started(), serializer.fromJson(events[0].data, TaskStarted::class.java))
        assertEquals(FixtureData.noted(1), serializer.fromJson(events[1].data, TaskNoted::class.java))
        assertEquals(FixtureData.noted(2), serializer.fromJson(events[2].data, TaskNoted::class.java))
        assertEquals(FixtureData.completed(), serializer.fromJson(events[3].data, TaskCompleted::class.java))
        assertEquals(FixtureData.user(user), serializer.fromJson(read(LoadJson(DbObjectName(schema, "mt_doc_interopuser"), user))!!, InteropUser::class.java))
    }

    @Test
    fun `the store's serializer writes what dotnet stored`() {
        // token for token: a 12.5 for the 12.50, or a Z for the +00:00, is a difference
        val events = read(StoredEvents(taskStream))!!
        assertEquals(emptyList<String>(), JsonShape.differences(events[0].data, WrittenForm.TASK_STARTED))
        assertEquals(emptyList<String>(), JsonShape.differences(events[1].data, WrittenForm.taskNoted(1)))
        assertEquals(emptyList<String>(), JsonShape.differences(events[3].data, WrittenForm.TASK_COMPLETED))
        assertEquals(emptyList<String>(), JsonShape.differences(read(LoadJson(DbObjectName(schema, "mt_doc_interopuser"), user))!!, WrittenForm.user(user)))
        // and the forms pinned in StoredForm, which the trees above are held against
        assertEquals(emptyList<String>(), JsonShape.differences(StoredForm.TASK_STARTED, WrittenForm.TASK_STARTED))
        assertEquals(emptyList<String>(), JsonShape.differences(StoredForm.TASK_COMPLETED, WrittenForm.TASK_COMPLETED))
        assertEquals(emptyList<String>(), JsonShape.differences(StoredForm.user(user), WrittenForm.user(user)))
    }

    @Test
    fun `enums are stored as integers in dotnet's declaration order`() {
        val started = tree(read(StoredEvents(taskStream))!![0].data)
        assertTrue(started["Priority"].isIntegralNumber, "an enum is a JSON number")
        assertEquals(2, started["Priority"].asInt(), "TaskPriority.High is the third member: ordinal 2")

        val document = tree(read(LoadJson(DbObjectName(schema, "mt_doc_interopuser"), user))!!)
        assertEquals(1, document["Priority"].asInt(), "TaskPriority.Normal: ordinal 1, in a document as in an event")
    }

    @Test
    fun `the document dotnet stored`() {
        // the spike's own query handler, unchanged, reads Marten's real document table
        val stored = read(LoadJson(DbObjectName(schema, "mt_doc_interopuser"), user))
        assertNotNull(stored, "mt_doc_interopuser is the table of the document type InteropUser")
        assertEquals(tree(StoredForm.user(user)), tree(stored!!))

        val (version, dotnetType) = read(StoredUserMetadata(user))!!
        assertNotNull(version, "mt_version is set on every write")
        assertEquals("MartenInterop.InteropUser", dotnetType, "a document's mt_dotnet_type is the CLR full name, without the assembly")
    }

    @Test
    fun `the optional metadata columns dotnet filled in the metadata shape`() {
        val events = read(StoredEvents(metadataTaskStream), metadataDs)!!
        val first = events[0]
        assertEquals("corr-7", first.correlationId)
        assertEquals("cause-3", first.causationId)
        assertEquals("interop-user", first.userName)
        assertEquals(tree("""{"region":"eu-west","attempt":2}"""), tree(first.headers!!), "headers are one jsonb object, values keeping their JSON type")

        // the session of the second commit set none of them
        val last = events[3]
        assertNull(last.correlationId); assertNull(last.causationId); assertNull(last.userName); assertNull(last.headers)
    }
}
