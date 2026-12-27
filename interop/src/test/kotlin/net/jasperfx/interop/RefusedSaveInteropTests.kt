package net.jasperfx.interop

import net.jasperfx.events.Tombstone
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Saves the server refuses in a statement behind their append (#54), on schemas .NET created: for each kind of refusal,
 * in both append modes, Marten and the JVM leave the same tombstones at the numbers the save drew and the same tag rows
 * and version rows, and a .NET process that knows nothing of the failures reads the JVM's tombstones and goes on
 * behind them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RefusedSaveInteropTests {
    /** One refused save: what it is refused by, and the names it uses, which no other has. */
    private class Refused(val kind: String, keyed: Boolean) {
        private fun stream() = if (keyed) "o'k/" + UUID.randomUUID() else UUID.randomUUID().toString()
        val stream = stream()
        val stored = stream()
        val title = "o'title " + UUID.randomUUID()
        val student: UUID = UUID.randomUUID()
        val course = "o'course " + UUID.randomUUID()
        val other = "o'other " + UUID.randomUUID()
        private val keyed = keyed

        fun json() = mapOf("kind" to kind, "stream" to stream, "stored" to stored, "title" to title, "student" to student.toString(), "course" to course, "other" to other)
        fun bound(stream: String): Any = if (keyed) stream else UUID.fromString(stream)
    }

    /** The exception's kind, its SQLSTATE where it is not the store's own exception for an append, and the numbers the session's events have, as either runtime answers. */
    private data class Answer(val kind: String, val error: String?, val sqlState: String?, val sequences: List<Long>)

    private val kinds = listOf("version", "start", "unique-index", "foreign-key", "sql")

    fun shapes(): List<String> = RefusedSaveShapes.names

    private fun schema(shape: String) = InteropShapes.schemaFor(shape, "_filled")

    @BeforeAll
    fun createSchemas() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.batch(shapes().map { DotnetHarness.Call("create-schema", it, schema(it)) })
    }

    private fun onMarten(shape: String, saves: List<Refused>): List<Answer> {
        val answered = DotnetHarness.run("refused-saves", shape, schema(shape), DotnetHarness.json.writeValueAsString(mapOf("saves" to saves.map { it.json() })))
        assertTrue(answered["tombstonesAwaited"].asBoolean())
        return answered["saves"].items().map { a -> Answer(a["kind"].asString(), a["error"].asString(), a["sqlState"].takeUnless { it.isNull }?.asString(), a["sequences"].items().map { it.asLong() }) }
    }

    /** The same saves on a store that is closed behind them: the close waits for the tombstones. */
    private fun onTheJvm(shape: String, saves: List<Refused>, observer: StoreObserver): List<Answer> =
        JvmStoreSchema.storeFor(shape, schema(shape), TestDataSource()) { it.observer(observer) }.use { store ->
            val keyed = shape == RefusedSaveShapes.KEYS_QUICK
            saves.map { r ->
                store.lightweightSession().use { s ->
                    val first = s.events.buildEvent(SeatTaken("ann")).also { it.withTags(listOf(TagStudent(r.student), TagCourse(r.course))) }
                    if (keyed) { s.events.startStream(r.stream, first); s.events.startStream(r.stored, SeatTaken("bob")) }
                    else { s.events.startStream(UUID.fromString(r.stream), first); s.events.startStream(UUID.fromString(r.stored), SeatTaken("bob")) }
                    s.store(RefusedNote(title = r.title))
                    s.saveChanges()
                }
                store.lightweightSession().use { s ->
                    val events = arrayOf<Any>(
                        s.events.buildEvent(SeatDropped("ann")).also { it.withTags(listOf(TagStudent(r.student), TagCourse(r.course))) },
                        s.events.buildEvent(SeatTaken("cal")).withTag(TagCourse(r.other)),
                    )
                    val action = if (keyed) s.events.append(r.stream, *events) else s.events.append(UUID.fromString(r.stream), *events)
                    when (r.kind) {
                        "version" -> if (keyed) s.events.appendExpectingVersion(r.stored, 9, SeatDropped("bob"))
                            else s.events.appendExpectingVersion(UUID.fromString(r.stored), 9, SeatDropped("bob"))
                        "start" -> if (keyed) s.events.startStream(r.stored, SeatDropped("bob")) else s.events.startStream(UUID.fromString(r.stored), SeatDropped("bob"))
                        "unique-index" -> s.store(RefusedNote(title = r.title))
                        "foreign-key" -> s.store(RefusedNote(title = r.title + "/orphan", ownerId = UUID.randomUUID()))
                        "sql" -> s.queueSqlCommand("select 1 / 0")
                        else -> error(r.kind)
                    }
                    val failure = try { s.saveChanges(); null } catch (e: Exception) { e }
                    val state = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
                    val name = if (failure is CommandException) "MartenCommandException" else failure?.javaClass?.simpleName
                    Answer(r.kind, name, state.takeUnless { r.kind == "version" || r.kind == "start" }, action.events().map { it.sequence() })
                }
            }
        }

    /** What a refused save left: its tombstones, its streams, and the tag rows and version rows of its three tags. */
    private fun left(shape: String, r: Refused, answer: Answer): List<String> {
        fun rows(sql: String, vararg values: Any) = rowsIn(schema(shape), sql, *values).map { it.toString() }
        val names = arrayOf(r.student.toString(), r.course, r.other)
        val events = rows("select (to_jsonb(e) - 'seq_id' - 'version' - 'stream_id' - 'id')::text, (version = seq_id)::text, seq_id - ? from mt_events e where seq_id = any(?) order by seq_id",
            answer.sequences.first(), answer.sequences.toLongArray())
        val streams = rows("select version, type, is_archived from mt_streams where id = ? or id = ? order by id = ?", r.bound(r.stream), r.bound(r.stored), r.bound(r.stored))
        val versions = rows("select array_position(?::text[], tag_value::text), tag_table, tenant_id from mt_dcb_tag_version where tag_value = any(?) order by version", names, names)
        val tags = rows("select 'student', count(*) from mt_event_tag_student where value = ? union all select 'course', count(*) from mt_event_tag_course where value = any(?)", r.student, names)
        return listOf("tombstones") + events + "streams" + streams + "versions" + versions + "tags" + tags
    }

    private fun sequence(shape: String): List<Long> =
        rowsIn(schema(shape), "select (select last_value from mt_events_sequence), max(seq_id), count(*) from mt_events").single().map { it!!.toLong() }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `a refused save leaves the same tombstones and version rows from either runtime and a fresh net process reads the jvm's`(shape: String) {
        val keyed = shape == RefusedSaveShapes.KEYS_QUICK
        val theirs = kinds.map { Refused(it, keyed) }
        val ours = kinds.map { Refused(it, keyed) }
        val told = ConcurrentLinkedQueue<String>()
        val marten = onMarten(shape, theirs)
        val before = rowsIn(schema(shape), "select max(seq_id) from mt_events").single()[0]!!.toLong()
        assertEquals(List(3) { before }, sequence(shape), "Marten leaves no gap")
        val jvm = onTheJvm(shape, ours, object : StoreObserver {
            override fun eventSequencesUnfilled(events: Int, sqlState: String?) { told.add("unfilled $events $sqlState") }
            override fun tombstoneWriteFailed(tombstones: Int, failure: Throwable) { told.add("failed $failure") }
        })

        // ---- the same refusals, and the numbers known
        assertEquals(kinds, marten.map { it.kind })
        assertEquals(marten.map { it.copy(sequences = emptyList()) }, jvm.map { it.copy(sequences = emptyList()) }, "the same failures")
        for (answer in marten + jvm) assertEquals(answer.sequences[0] + 1, answer.sequences[1], "$answer")
        assertTrue((marten + jvm).all { it.sequences[0] > 0 })
        assertEquals(emptyList<String>(), told.toList())

        // ---- the same rows, and no gap
        for ((i, kind) in kinds.withIndex()) {
            val left = left(shape, theirs[i], marten[i])
            assertEquals(left, left(shape, ours[i], jvm[i]), kind)
            assertEquals(2, left.count { "JasperFx.Events.Tombstone" in it }, "$kind: $left")
            if (i == 0) Results.line("refused-saves-interop", "- $shape, what a save refused by $kind leaves on both: $left")
        }
        val after = sequence(shape)
        assertEquals(List(3) { after[0] }, after, "nor does the JVM")
        Results.line("refused-saves-interop", "- $shape: ${marten.zip(jvm).joinToString { (m, j) -> "${m.kind} (${m.error}, ${m.sqlState}) at ${m.sequences} and ${j.sequences}" }}; last_value, max, count: $after")

        // ---- a fresh .NET process reads the JVM's tombstones, whatever refused the save
        val streams = rowsIn(schema(shape), "select distinct stream_id::text from mt_events where seq_id = any(?)", jvm.flatMap { it.sequences }.toLongArray()).map { it[0]!! }
        val read = DotnetHarness.run("event-calls", shape, schema(shape),
            """{"steps":[{"op":"read","stream":${DotnetHarness.json.writeValueAsString(streams.single())},"snapshots":[],"log":false}]}""")["steps"].items().single()
        assertTrue(read["ok"].asBoolean(), "$read")
        val found = read["events"].items().associateBy { it["sequence"].asLong() }
        for (answer in jvm) for (sequence in answer.sequences) {
            assertEquals("JasperFx.Events.Tombstone", found.getValue(sequence)["clrType"].asString(), "${answer.kind} at $sequence")
            assertEquals("tombstone", found.getValue(sequence)["eventTypeName"].asString())
        }

        // ---- and appends to the JVM's streams, reads by their tags and decides on them behind the tombstones
        val calls = ours.flatMap { r ->
            val course = mapOf("type" to "course", "value" to r.course)
            listOf(
                mapOf("call" to "query", "where" to listOf(course)),
                mapOf("call" to "fetch", "where" to listOf(course)),
                mapOf("call" to "decide", "events" to listOf(mapOf("kind" to "dropped", "who" to "dot", "tags" to listOf(course)))),
                mapOf("call" to "append", "stream" to r.stream, "events" to listOf(mapOf("kind" to "taken", "who" to "eve"))),
                mapOf("call" to "save"),
            )
        }
        val answers = DotnetHarness.run("tag-calls", shape, schema(shape), DotnetHarness.json.writeValueAsString(mapOf("scripts" to listOf(mapOf("calls" to calls)))))["scripts"].items().single()["answers"].items()
        assertEquals(emptyList<String>(), answers.filter { !it["error"].isNull }.map { it.toString() })
        assertEquals(kinds.map { 1 }, answers.filter { it["call"].asString() == "query" }.map { it["result"].size() }, "one event under each course: the refused save's are not there")
        val last = sequence(shape)
        assertEquals(List(3) { after[0] + 10 }, last)
        for (r in ours) assertEquals("2", rowsIn(schema(shape), "select version from mt_streams where id = ?", r.bound(r.stream)).single()[0])
        assertEquals(Tombstone.DOTNET_TYPE_NAME, rowsIn(schema(shape), "select mt_dotnet_type from mt_events where seq_id = ?", jvm[0].sequences[0]).single()[0])
    }
}
