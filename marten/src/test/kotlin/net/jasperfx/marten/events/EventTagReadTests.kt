package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.compliance.AssignmentSubmitted
import net.jasperfx.marten.compliance.CourseId
import net.jasperfx.marten.compliance.StudentCourseEnrollment
import net.jasperfx.marten.compliance.StudentDropped
import net.jasperfx.marten.compliance.StudentEnrolled
import net.jasperfx.marten.compliance.StudentId
import net.jasperfx.marten.test.WireCounter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** Folds with no order and no id, so an event read twice is counted twice. */
@net.jasperfx.projections.Aggregate
class EnrollmentFolds {
    var folded: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: StudentEnrolled) { folded++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: StudentDropped) { folded++ }
}

/**
 * The reads by tags and the tag filters of an event query (#51), in `events_tag_reads` and `events_tag_reads_quick`.
 *
 * Marten's tests ported here, by their names (Marten 10.7.0, `src/EventSourcingTests/Dcb`):
 *
 * - `Bug_5897_tag_tables_queries_over_several_tag_types.cs`: 3 of 3, without the boundaries they fetch.
 * - `Bug_6314_dcb_reads_leave_skipped_events_out.cs`: 4 of 5; the fifth fetches a boundary.
 * - `event_query_tag_values_tests.cs`: 3 of 6. The others are about `IEventStore.QueryByTagsAsync(dictionary)`, the
 *   monitoring interface's, which is not here; the names it takes are `TagTypeRegistrationTests`'.
 * - `dcb_tag_queries_on_a_query_session.cs`: 5 of 5.
 * - `dcb_tag_queries_in_a_batch.cs`: the tenants; the other three are `DcbTagQueryAndConsistencyCompliance`'s.
 *
 * `dcb_documentation_samples.cs` holds the same facts as `DcbTagQueryAndConsistencyCompliance`.
 */
abstract class EventTagReadTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun enrollments(tenancy: TenancyStyle = TenancyStyle.SINGLE): DocumentStore = storeOptions { options ->
        options.events { events ->
            events.tenancyStyle(tenancy)
            events.addEventTypes(listOf(StudentEnrolled::class.java, AssignmentSubmitted::class.java, StudentDropped::class.java))
            events.registerTagType(StudentId::class.java, "student").registerTagType(CourseId::class.java, "course")
        }
    }

    private fun append(tenant: String?, data: Any, vararg tags: Any): UUID {
        val streamId = UUID.randomUUID()
        (if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)).use {
            it.events.append(streamId, it.events.buildEvent(data).withTags(tags.asList()))
            it.saveChanges()
        }
        return streamId
    }

    private fun name(event: EventEnvelope<*>): String = when (val data = event.data()) {
        is StudentEnrolled -> data.studentName
        is StudentDropped -> data.reason
        is AssignmentSubmitted -> data.assignmentName
        else -> error(data.toString())
    }

    // =========== Marten: Bug_5897_tag_tables_queries_over_several_tag_types.cs

    @Test
    fun an_event_matched_by_two_values_of_one_tag_type_is_read_once() {
        enrollments()
        val copiedFrom = StudentId(UUID.randomUUID())
        val copier = StudentId(UUID.randomUUID())
        append(null, StudentEnrolled("homework copied", "Math"), copiedFrom, copier)
        val query = EventTagQuery().or(copiedFrom).or(copier)

        assertEquals(1, session.events.queryByTags(query).size)
        assertEquals(1, session.events.aggregateByTags(EnrollmentFolds::class.java, query)!!.folded)
    }

    @Test
    fun conditions_over_two_tag_types_select_exactly_their_events() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        append(null, StudentEnrolled("student enrolled", "Math"), student)
        append(null, StudentDropped("student dropped"), student) // type not selected
        append(null, StudentDropped("course dropped"), course)
        append(null, StudentEnrolled("both", "Math"), student, course)
        append(null, StudentEnrolled("someone else", "Math"), StudentId(UUID.randomUUID()))

        // the student's enrolments, and anything for the course
        val query = EventTagQuery().or(StudentEnrolled::class.java, student).or(course)

        assertEquals(listOf("student enrolled", "course dropped", "both"), session.events.queryByTags(query).map(::name))
        assertEquals(3, session.events.aggregateByTags(EnrollmentFolds::class.java, query)!!.folded)
        assertTrue(session.events.eventsExist(query))
    }

    @Test
    fun conditions_over_two_tag_types_stay_within_the_tenant() {
        enrollments(TenancyStyle.CONJOINED)
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        append("tenant-a", StudentEnrolled("a student", "Math"), student)
        append("tenant-a", StudentEnrolled("a course", "Math"), course)
        append("tenant-b", StudentEnrolled("b student", "Math"), student)
        append("tenant-b", StudentEnrolled("b course", "Math"), course)

        store.lightweightSession("tenant-a").use {
            assertEquals(listOf("a student", "a course"), it.events.queryByTags(EventTagQuery().or(student).or(course)).map(::name))
            assertEquals(
                listOf("a student"), it.events.queryByTags(EventTagQuery().or(StudentEnrolled::class.java, student), true).map(::name),
            )
        }
    }

    // =========== Marten: Bug_6314_dcb_reads_leave_skipped_events_out.cs

    /** One course with two tagged events, the second marked skipped, and one whose only tagged event is. */
    private fun seedSkipped(column: String = "is_skipped"): Pair<CourseId, CourseId> {
        enrollments()
        val course = CourseId(UUID.randomUUID())
        val onlySkipped = CourseId(UUID.randomUUID())
        append(null, StudentEnrolled("Alice", "Math"), course)
        val bad = append(null, AssignmentSubmitted("poison", 0), course)
        val lonely = append(null, AssignmentSubmitted("lonely", 0), onlySkipped)
        for (stream in listOf(bad, lonely)) assertEquals(1, rows.update("mt_events", "$column = true", "where stream_id = ?", stream))
        return course to onlySkipped
    }

    @ParameterizedTest
    @ValueSource(strings = ["is_skipped", "is_archived"])
    fun query_by_tags_leaves_skipped_events_out(column: String) {
        val (course) = seedSkipped(column)

        assertEquals(listOf("Alice"), session.events.queryByTags(EventTagQuery().or(course)).map(::name))
    }

    @Test
    fun aggregate_by_tags_does_not_fold_skipped_events() {
        val (course) = seedSkipped()

        val aggregate = session.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(course))!!
        assertEquals("Alice", aggregate.studentName)
        assertEquals(emptyList<String>(), aggregate.assignments)
    }

    @ParameterizedTest
    @ValueSource(strings = ["is_skipped", "is_archived"])
    fun events_exist_does_not_count_a_skipped_event(column: String) {
        val (course, onlySkipped) = seedSkipped(column)

        assertFalse(session.events.eventsExist(EventTagQuery().or(onlySkipped)))
        assertTrue(session.events.eventsExist(EventTagQuery().or(course)))
    }

    @Test
    fun batched_reads_leave_skipped_events_out() {
        val (course, onlySkipped) = seedSkipped()

        val batch = session.createBatchQuery()
        val events = batch.events.queryByTags(EventTagQuery().or(course))
        val aggregate = batch.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(course))
        val exists = batch.events.eventsExist(EventTagQuery().or(onlySkipped))
        batch.execute()

        assertEquals(listOf("Alice"), events.get().map(::name))
        assertEquals(emptyList<String>(), aggregate.get()!!.assignments)
        assertFalse(exists.get())
    }

    // =========== Marten: event_query_tag_values_tests.cs

    /** Two tagged events, a decoy at another value of the same type, and an untagged event. */
    private fun seedValues(): StudentId {
        enrollments()
        val matching = StudentId(UUID.randomUUID())
        append(null, StudentEnrolled("Alice", "Math"), matching)
        append(null, AssignmentSubmitted("HW1", 90), matching)
        append(null, StudentEnrolled("Bob", "Math"), StudentId(UUID.randomUUID()))
        append(null, StudentEnrolled("Carol", "Art"))
        return matching
    }

    private fun query(configure: (EventQuery.Builder) -> EventQuery.Builder) =
        session.events.queryEvents(configure(EventQuery.builder().pageSize(1000)).build())

    @Test
    fun tag_values_filter() {
        val matching = seedValues()

        val result = query { it.tagValue("student", matching.value.toString()) }

        assertEquals(2, result.totalCount())
        assertEquals(listOf("Alice", "HW1"), result.events().map(::name))
    }

    @Test
    fun tag_values_match_a_value_regardless_of_casing() {
        val matching = seedValues()

        assertEquals(2, query { it.tagValue("student", matching.value.toString().uppercase()) }.totalCount())
    }

    @Test
    fun multiple_tag_values_and_together() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        append(null, StudentEnrolled("Alice", "Math"), student, course)
        append(null, AssignmentSubmitted("HW1", 90), student)
        append(null, AssignmentSubmitted("HW2", 80), course)

        val result = query { it.tagValue("student", student.value.toString()).tagValue("course", course.value.toString()) }

        assertEquals(1, result.totalCount())
        assertEquals("Alice", name(result.events().single()))
    }

    // =========== Marten: dcb_tag_queries_on_a_query_session.cs and dcb_tag_queries_in_a_batch.cs

    private fun appendOnTwoStreams(student: StudentId, course: CourseId, studentName: String, assignment: String, tenant: String? = null) {
        append(tenant, StudentEnrolled(studentName, "Math"), student, course)
        append(tenant, AssignmentSubmitted(assignment, 90), student, course)
    }

    @Test
    fun query_by_tags_through_a_query_session() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        appendOnTwoStreams(student, CourseId(UUID.randomUUID()), "Alice", "HW1")

        val events = store.querySession().use { it.events.queryByTags(EventTagQuery().or(student)) }

        assertEquals(listOf("Alice", "HW1"), events.map(::name))
        assertNotEquals(events[0].streamId(), events[1].streamId())
        assertNull(events[0].tags(), "nobody asked for the tags")
    }

    @Test
    fun aggregate_by_tags_through_a_query_session() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        appendOnTwoStreams(student, course, "Alice", "HW1")

        val enrollment = store.querySession().use { it.events.aggregateByTags<StudentCourseEnrollment>(EventTagQuery().or(student).or(course)) }!!

        assertEquals("Alice", enrollment.studentName)
        assertEquals(listOf("HW1"), enrollment.assignments)
    }

    @Test
    fun aggregate_by_tags_through_a_query_session_is_null_without_events() {
        enrollments()

        assertNull(store.querySession().use { it.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(StudentId(UUID.randomUUID()))) })
    }

    @Test
    fun events_exist_through_a_query_session() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        appendOnTwoStreams(student, CourseId(UUID.randomUUID()), "Alice", "HW1")

        store.querySession().use {
            assertTrue(it.events.eventsExist(EventTagQuery().or(student)))
            assertFalse(it.events.eventsExist(EventTagQuery().or(StudentId(UUID.randomUUID()))))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun tag_queries_through_a_query_session_are_isolated_by_tenant(batched: Boolean) {
        enrollments(TenancyStyle.CONJOINED)
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        appendOnTwoStreams(student, course, "Alice", "HW-A", "tenant-a")
        appendOnTwoStreams(student, course, "Bob", "HW-B", "tenant-b")
        val query = EventTagQuery().or(student)

        for ((tenant, expected) in listOf("tenant-a" to listOf("Alice", "HW-A"), "tenant-b" to listOf("Bob", "HW-B"), "tenant-c" to emptyList())) {
            store.querySession(tenant).use { session ->
                val events: List<EventEnvelope<*>>
                val enrollment: StudentCourseEnrollment?
                val exists: Boolean
                if (batched) {
                    val batch = session.createBatchQuery()
                    val read = batch.events.queryByTags(query)
                    val folded = batch.events.aggregateByTags<StudentCourseEnrollment>(query)
                    val found = batch.events.eventsExist(query)
                    batch.execute()
                    events = read.get()
                    enrollment = folded.get()
                    exists = found.get()
                } else {
                    events = session.events.queryByTags(query)
                    enrollment = session.events.aggregateByTags(query)
                    exists = session.events.eventsExist(query)
                }
                assertEquals(expected, events.map(::name))
                assertEquals(expected.firstOrNull(), enrollment?.studentName)
                assertEquals(expected.isNotEmpty(), exists)
            }
        }
    }

    // =========== The JVM's own

    /** Marten reads the tags of a page with one more query; here they are columns of the read. */
    @Test
    fun every_read_is_one_round_trip() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        appendOnTwoStreams(student, course, "Alice", "HW1")
        val query = EventTagQuery().or(student).or(StudentEnrolled::class.java, course)

        store.querySession().use { session ->
            session.events.eventsExist(query)
            fun roundTrips(work: () -> Unit) = WireCounter.roundTripsOf { work() }
            assertEquals(1, roundTrips { assertEquals(2, session.events.queryByTags(query).size) })
            assertEquals(1, roundTrips { assertEquals(2, session.events.queryByTags(query, true)[0].tags().size) })
            assertEquals(1, roundTrips { assertTrue(session.events.eventsExist(query)) })
            assertEquals(1, roundTrips { assertNotNull(session.events.aggregateByTags(StudentCourseEnrollment::class.java, query)) })
            assertEquals(1, roundTrips { session.events.queryEvents(EventQuery.builder().tagConditions(query).includeTags(true).build()) })
            assertEquals(1, roundTrips {
                val batch = session.createBatchQuery()
                batch.events.queryByTags(query, true)
                batch.events.aggregateByTags(StudentCourseEnrollment::class.java, query)
                batch.events.eventsExist(query)
                batch.execute()
            })
        }
    }

    @Test
    fun a_query_that_cannot_be_answered_is_refused_and_nothing_is_sent() {
        enrollments()
        store.storage.applyAllConfiguredChangesToDatabase()

        store.querySession().use { session ->
            assertEquals(0, WireCounter.roundTripsOf {
                assertThrows(IllegalArgumentException::class.java) { session.events.queryByTags(EventTagQuery()) }
                assertThrows(IllegalArgumentException::class.java) { session.events.eventsExist(EventTagQuery()) }
                assertThrows(IllegalArgumentException::class.java) { session.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery()) }
                val e = assertThrows(IllegalStateException::class.java) { session.events.queryByTags(EventTagQuery().or(TeamId(UUID.randomUUID()))) }
                assertTrue(e.message!!.contains("TeamId"), e.message)
            })
        }
    }

    /** Stored text, whatever is in it, is a bound value on every path a tag takes. */
    @Test
    fun a_tag_value_is_a_value() {
        val hostile = listOf(
            "k'; drop table mt_events; --", "\"quoted\" and 'single'", "back\\slash \\' trailing \\", "dollar \$\$ quote", "? and ?? and \$1",
            "/* opened, -- dashed", "unicode é 中文 😀, a line\nbreak", "{brace},comma\"", "NULL", "", " ",
        )
        storeOptions { options -> options.events { it.addEventType(MatchNoted::class.java).registerTagType(SeasonCode::class.java, "season") } }
        for (text in hostile) {
            val streamId = UUID.randomUUID()
            store.lightweightSession().use {
                it.events.append(streamId, it.events.buildEvent(MatchNoted(text)).withTags(listOf(SeasonCode(text), SeasonCode("$text again"))))
                it.saveChanges()
            }
            store.querySession().use {
                val read = it.events.queryByTags(EventTagQuery().or(SeasonCode(text)).or(SeasonCode("$text again")), true).single()
                assertEquals(setOf(SeasonCode(text), SeasonCode("$text again")), read.tags().map { tag -> tag.value() }.toSet())
                assertTrue(it.events.eventsExist(EventTagQuery().or(MatchNoted::class.java, SeasonCode(text))))
                assertEquals(1, it.events.queryEvents(EventQuery.builder().tagValue("season", text).build()).totalCount(), text)
            }
        }
        assertEquals(hostile.size * 2L, rows.count("mt_event_tag_season"))
        assertEquals(hostile.size * 4L, rows.count("mt_dcb_tag_version"))
        val last = store.querySession().use { it.events.queryByTags(EventTagQuery().or(SeasonCode(hostile[0]))).single().streamId() }
        store.advanced.clean.deleteSingleEventStream(last)
        assertEquals((hostile.size - 1) * 4L, rows.count("mt_dcb_tag_version"))
    }
}

class EventTagReadTests : EventTagReadTestsBase("events_tag_reads", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickEventTagReadTests : EventTagReadTestsBase("events_tag_reads_quick", EventAppendMode.QUICK)
