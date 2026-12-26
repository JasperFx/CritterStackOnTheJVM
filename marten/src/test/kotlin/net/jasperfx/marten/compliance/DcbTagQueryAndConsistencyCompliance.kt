package net.jasperfx.marten.compliance

import java.util.UUID
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventTag
import net.jasperfx.events.tags.EventBoundary
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.compliance.fixture.ComplianceDcbDiscoveredFixture
import net.jasperfx.marten.compliance.fixture.ComplianceDcbFixture
import net.jasperfx.marten.compliance.fixture.ComplianceDcbUnroutedFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.projections.Aggregate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

// Strong-typed tag identifiers
data class StudentId(val value: UUID)

data class CourseId(val value: UUID)

data class StudentEnrolled(val studentName: String, val courseName: String)

data class AssignmentSubmitted(val assignmentName: String, val score: Int)

data class StudentDropped(val reason: String)

/** An event with no member of a tag type: nothing can be inferred from it. */
data class SystemNotification(val message: String)

/** Event carrying tag-typed members, so the store can infer its tags without `withTag()`. */
data class StudentGraded(val studentId: StudentId, val courseId: CourseId, val grade: Int)

class StudentCourseEnrollment {
    var id: UUID = UUID(0L, 0L)
    var studentName: String = ""
    var courseName: String = ""
    var assignments: MutableList<String> = ArrayList()
    var isDropped: Boolean = false

    fun apply(e: StudentEnrolled) {
        studentName = e.studentName
        courseName = e.courseName
    }

    fun apply(e: AssignmentSubmitted) { assignments.add(e.assignmentName) }

    fun apply(@Suppress("UNUSED_PARAMETER") e: StudentDropped) { isDropped = true }
}

/**
 * A pure DCB boundary aggregate: conventional `apply` methods but no id, because a tag query that spans streams defines
 * it and no one stream does. `@Aggregate`, C#'s `[BoundaryAggregate]`, is what makes the KSP processor take it. It is
 * registered nowhere: the store finds its evolver at its first use (jasperfx#718).
 */
@Aggregate
class CourseLoad {
    var enrollments: Int = 0
    var assignments: Int = 0

    fun apply(@Suppress("UNUSED_PARAMETER") e: StudentEnrolled) { enrollments++ }

    fun apply(@Suppress("UNUSED_PARAMETER") e: AssignmentSubmitted) { assignments++ }

    fun apply(@Suppress("UNUSED_PARAMETER") e: StudentDropped) { enrollments-- }
}

/**
 * A strong-typed identifier that is never registered as a tag type: it becomes one only because a projection is keyed
 * by it (jasperfx#1349).
 */
data class HelpdeskTicketId(val value: UUID)

data class TicketRaised(val title: String)

data class TicketTriaged(val priority: String)

/** Snapshotted inline, so its projection is keyed by [HelpdeskTicketId]. */
class HelpdeskTicket {
    var id: HelpdeskTicketId? = null
    var title: String = ""
    var priority: String? = null

    fun apply(e: TicketTriaged) { priority = e.priority }

    companion object {
        @JvmStatic
        fun create(e: EventEnvelope<TicketRaised>): HelpdeskTicket = HelpdeskTicket().apply {
            id = HelpdeskTicketId(e.streamId())
            title = e.data().title
        }
    }
}

/**
 * Dynamic Consistency Boundary behavior: tagging events, querying and aggregating across streams by tag, and the
 * optimistic consistency check of a boundary fetched for writing, directly and batched. JasperFx.Events.ComplianceTests'
 * `Suites/DcbTagQueryAndConsistencyCompliance.cs` at JasperFx 3.35.0.
 */
class DcbTagQueryAndConsistencyCompliance : EventStoreComplianceSuite<ComplianceDcbFixture>(ComplianceDcbFixture::class.java) {
    @Test
    fun can_query_events_by_single_tag() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())

        val session = openSession()
        val enrolled = session.events.buildEvent(StudentEnrolled("Alice", "Math"))
        enrolled.withTags(listOf(studentId, courseId))
        session.events.append(UUID.randomUUID(), enrolled)
        session.saveChanges()

        val events = session.events.queryByTags(EventTagQuery().or(studentId))

        assertEquals("Alice", (events.single().data() as StudentEnrolled).studentName)
    }

    @Test
    fun can_query_events_by_multiple_tags_with_or() {
        val student1 = StudentId(UUID.randomUUID())
        val student2 = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())

        val session = openSession()
        session.events.append(UUID.randomUUID(), session.events.buildEvent(StudentEnrolled("Alice", "Math")).withTags(listOf(student1, course)))
        session.events.append(UUID.randomUUID(), session.events.buildEvent(StudentEnrolled("Bob", "Math")).withTags(listOf(student2, course)))
        session.saveChanges()

        assertEquals(2, session.events.queryByTags(EventTagQuery().or(student1).or(student2)).size)
    }

    /**
     * The core DCB case: events of different streams carry DIFFERENT single tags and the query combines distinct tag
     * types with OR. Each matching event carries only one of the queried tag types: a guard against an INNER JOIN that
     * would need every event to carry all of them.
     */
    @Test
    fun can_query_events_across_distinct_tag_types_with_or() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())

        val session = openSession()
        session.events.append(UUID.randomUUID(), session.events.buildEvent(StudentEnrolled("Alice", "Math")).withTag(studentId))
        session.events.append(UUID.randomUUID(), session.events.buildEvent(AssignmentSubmitted("HW1", 95)).withTag(courseId))
        session.saveChanges()

        val events = session.events.queryByTags(EventTagQuery().or(studentId).or(courseId))

        assertEquals(2, events.size)
        assertTrue(events.any { it.data() is StudentEnrolled })
        assertTrue(events.any { it.data() is AssignmentSubmitted })
    }

    @Test
    fun can_query_events_by_tag_with_event_type_filter() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())

        val session = openSession()
        session.events.append(
            UUID.randomUUID(),
            session.events.buildEvent(StudentEnrolled("Alice", "Math")).withTags(listOf(studentId, courseId)),
            session.events.buildEvent(AssignmentSubmitted("HW1", 95)).withTags(listOf(studentId, courseId)),
        )
        session.saveChanges()

        val events = session.events.queryByTags(EventTagQuery().or(AssignmentSubmitted::class.java, studentId))

        assertEquals("HW1", (events.single().data() as AssignmentSubmitted).assignmentName)
    }

    @Test
    fun query_returns_empty_when_no_matching_tags() {
        val session = openSession()
        appendTaggedEvent(session, UUID.randomUUID(), StudentEnrolled("Alice", "Math"), StudentId(UUID.randomUUID()), CourseId(UUID.randomUUID()))

        assertEquals(0, session.events.queryByTags(EventTagQuery().or(StudentId(UUID.randomUUID()))).size)
    }

    @Test
    fun can_aggregate_events_by_tags() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())

        val session = openSession()
        session.events.append(
            UUID.randomUUID(),
            session.events.buildEvent(StudentEnrolled("Alice", "Math")).withTags(listOf(studentId, courseId)),
            session.events.buildEvent(AssignmentSubmitted("HW1", 95)).withTags(listOf(studentId, courseId)),
        )
        session.saveChanges()

        val aggregate = shouldNotBeNull(
            session.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(studentId).or(courseId)),
        )

        assertEquals("Alice", aggregate.studentName)
        assertEquals("Math", aggregate.courseName)
        assertEquals(listOf("HW1"), aggregate.assignments)
    }

    @Test
    fun aggregate_by_tags_returns_null_when_no_events() {
        assertNull(openSession().events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(StudentId(UUID.randomUUID()))))
    }

    /** jasperfx#718: the type has no id, and the events matched, so the store has to fold it without one. */
    @Test
    fun can_aggregate_by_tags_into_identity_less_boundary_aggregate() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())

        val session = openSession()
        session.events.append(
            UUID.randomUUID(),
            session.events.buildEvent(StudentEnrolled("Alice", "Math")).withTags(listOf(studentId, courseId)),
            session.events.buildEvent(AssignmentSubmitted("HW1", 95)).withTags(listOf(studentId, courseId)),
        )
        session.saveChanges()

        val aggregate = shouldNotBeNull(session.events.aggregateByTags(CourseLoad::class.java, EventTagQuery().or(studentId)))

        assertEquals(1, aggregate.enrollments)
        assertEquals(1, aggregate.assignments)
    }

    @Test
    fun events_across_multiple_streams_can_be_queried_by_tag() {
        val studentId = StudentId(UUID.randomUUID())

        val session = openSession()
        session.events.append(
            UUID.randomUUID(), session.events.buildEvent(StudentEnrolled("Alice", "Math")).withTags(listOf(studentId, CourseId(UUID.randomUUID()))),
        )
        session.events.append(
            UUID.randomUUID(), session.events.buildEvent(StudentEnrolled("Alice", "Science")).withTags(listOf(studentId, CourseId(UUID.randomUUID()))),
        )
        session.saveChanges()

        assertEquals(2, session.events.queryByTags(EventTagQuery().or(studentId)).size)
    }

    @Test
    fun query_events_ordered_by_sequence() {
        val tags = listOf(StudentId(UUID.randomUUID()), CourseId(UUID.randomUUID()))

        val session = openSession()
        session.events.append(
            UUID.randomUUID(),
            session.events.buildEvent(StudentEnrolled("Alice", "Math")).withTags(tags),
            session.events.buildEvent(AssignmentSubmitted("HW1", 90)).withTags(tags),
            session.events.buildEvent(AssignmentSubmitted("HW2", 85)).withTags(tags),
        )
        session.saveChanges()

        val events = session.events.queryByTags(EventTagQuery().or(tags[0]))

        assertEquals(3, events.size)
        assertTrue(events[0].sequence() < events[1].sequence())
        assertTrue(events[1].sequence() < events[2].sequence())
    }

    @Test
    fun events_exist_returns_true_when_matching_events_found() {
        val studentId = StudentId(UUID.randomUUID())
        val session = openSession()
        appendTaggedEvent(session, UUID.randomUUID(), StudentEnrolled("Alice", "Math"), studentId, CourseId(UUID.randomUUID()))

        // Existence check: no event loading
        assertTrue(session.events.eventsExist(EventTagQuery().or(studentId)))
    }

    @Test
    fun events_exist_returns_false_when_no_matching_events() {
        assertFalse(openSession().events.eventsExist(EventTagQuery().or(StudentId(UUID.randomUUID()))))
    }

    @Test
    fun events_exist_with_event_type_filter() {
        val studentId = StudentId(UUID.randomUUID())
        val session = openSession()
        appendTaggedEvent(session, UUID.randomUUID(), StudentEnrolled("Alice", "Math"), studentId, CourseId(UUID.randomUUID()))

        assertTrue(session.events.eventsExist(EventTagQuery().or(StudentEnrolled::class.java, studentId)))

        // No AssignmentSubmitted was appended
        assertFalse(session.events.eventsExist(EventTagQuery().or(AssignmentSubmitted::class.java, studentId)))
    }

    @Test
    fun events_exist_via_batch_query_positive() {
        val studentId = StudentId(UUID.randomUUID())
        appendTaggedEvent(openSession(), UUID.randomUUID(), StudentEnrolled("Alice", "Math"), studentId, CourseId(UUID.randomUUID()))

        val batch = openSession().createBatchQuery()
        val exists = batch.events.eventsExist(EventTagQuery().or(studentId))
        batch.execute()

        assertTrue(exists.get())
    }

    @Test
    fun events_exist_via_batch_query_negative() {
        val batch = openSession().createBatchQuery()
        val exists = batch.events.eventsExist(EventTagQuery().or(StudentId(UUID.randomUUID())))
        batch.execute()

        assertFalse(exists.get())
    }

    // ---- Batched tag reads (jasperfx#1472) ----

    private fun appendOnTwoStreams(studentId: StudentId, courseId: CourseId, studentName: String, assignment: String) {
        val session = openSession()
        session.events.append(UUID.randomUUID(), session.events.buildEvent(StudentEnrolled(studentName, "Math")).withTags(listOf(studentId, courseId)))
        session.events.append(UUID.randomUUID(), session.events.buildEvent(AssignmentSubmitted(assignment, 90)).withTags(listOf(studentId, courseId)))
        session.saveChanges()
    }

    /** Marten `dcb_tag_queries_in_a_batch.query_and_aggregate_by_tags_in_a_query_session_batch`. */
    @Test
    fun query_and_aggregate_by_tags_in_a_query_session_batch() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())
        appendOnTwoStreams(studentId, courseId, "Alice", "HW1")

        val query = resources.add(store.querySession())
        val batch = query.createBatchQuery()
        val queried = batch.events.queryByTags(EventTagQuery().or(studentId))
        val aggregated = batch.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(studentId).or(courseId))
        val missing = batch.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(StudentId(UUID.randomUUID())))
        batch.execute()

        val events = queried.get()
        assertEquals(2, events.size)
        assertEquals("Alice", (events[0].data() as StudentEnrolled).studentName)
        assertEquals("HW1", (events[1].data() as AssignmentSubmitted).assignmentName)
        assertNotEquals(events[0].streamId(), events[1].streamId())

        // The same events, in the same order, as the session's own read
        assertEquals(query.events.queryByTags(EventTagQuery().or(studentId)).map { it.sequence() }, events.map { it.sequence() })

        val enrollment = shouldNotBeNull(aggregated.get())
        assertEquals("Alice", enrollment.studentName)
        assertEquals(listOf("HW1"), enrollment.assignments)

        assertNull(missing.get())
    }

    /**
     * Marten `dcb_tag_queries_in_a_batch.a_batched_aggregate_by_tags_adds_no_boundary_check_to_the_save`: a batched
     * `aggregateByTags` is a read, not a boundary.
     */
    @Test
    fun a_batched_aggregate_by_tags_adds_no_boundary_check_to_the_save() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())
        appendOnTwoStreams(studentId, courseId, "Alice", "HW1")

        val tagQuery = EventTagQuery().or(studentId)

        val session = openSession()
        val batch = session.createBatchQuery()
        val enrollment = batch.events.aggregateByTags(StudentCourseEnrollment::class.java, tagQuery)
        batch.execute()
        assertEquals(listOf("HW1"), enrollment.get()!!.assignments)

        // Another session appends under the same tag after the read
        appendOnTwoStreams(studentId, courseId, "Alice", "HW2")

        // A boundary fetched for writing would fail this save
        appendTaggedEvent(session, UUID.randomUUID(), AssignmentSubmitted("HW3", 80), studentId, courseId)

        assertEquals(listOf("HW1", "HW2", "HW3"), openSession().events.aggregateByTags(StudentCourseEnrollment::class.java, tagQuery)!!.assignments)
    }

    /** Marten `dcb_tag_queries_in_a_batch.a_batched_tag_query_needs_a_condition`. */
    @Test
    fun a_batched_tag_query_needs_a_condition() {
        val batch = resources.add(store.querySession()).createBatchQuery()
        assertThrows<IllegalArgumentException> { batch.events.queryByTags(EventTagQuery()) }
        assertThrows<IllegalArgumentException> { batch.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery()) }
    }

    // ---- jasperfx#1349: a projection's strong-typed identity is a tag type without registerTagType ----

    @Test
    fun a_projection_identity_can_be_queried_as_a_tag_without_registering_it(discovered: ComplianceDcbDiscoveredFixture) {
        use(discovered)

        val streamId = UUID.randomUUID()
        val ticket = HelpdeskTicketId(streamId)
        val other = HelpdeskTicketId(UUID.randomUUID())

        openSession().use { session ->
            session.events.append(
                streamId,
                session.events.buildEvent(TicketRaised("Printer on fire")).withTag(ticket),
                session.events.buildEvent(TicketTriaged("High")).withTag(ticket),
            )
            session.events.append(other.value, session.events.buildEvent(TicketRaised("Coffee machine")).withTag(other))
            session.saveChanges()
        }

        val reader = openSession()
        val query = EventTagQuery().or(ticket)

        assertEquals(
            listOf<Class<*>>(TicketRaised::class.java, TicketTriaged::class.java),
            reader.events.queryByTags(query).map { it.data().javaClass },
        )

        assertTrue(reader.events.eventsExist(query))

        val aggregate = shouldNotBeNull(reader.events.aggregateByTags(HelpdeskTicket::class.java, query))
        assertEquals("Printer on fire", aggregate.title)
        assertEquals("High", aggregate.priority)
    }

    @Test
    fun a_discovered_tag_type_bounds_the_projected_aggregate(discovered: ComplianceDcbDiscoveredFixture) {
        use(discovered)

        val registration = shouldNotBeNull(store.events.registry.findTagType(HelpdeskTicketId::class.java))

        assertEquals(HelpdeskTicket::class.java, registration.aggregateType())
        assertEquals(UUID::class.java, registration.simpleType())
    }

    // ---- jasperfx#1350: the read-only tag queries through a plain query session ----

    @Test
    fun tag_queries_answer_through_a_plain_query_session() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())
        val stranger = StudentId(UUID.randomUUID())

        appendTaggedEvent(openSession(), UUID.randomUUID(), StudentEnrolled("Alice", "Math"), studentId, courseId)
        appendTaggedEvent(openSession(), UUID.randomUUID(), AssignmentSubmitted("HW1", 95), studentId, courseId)

        val events = resources.add(store.querySession()).events
        val query = EventTagQuery().or(studentId)

        assertTrue(events.eventsExist(query))
        assertFalse(events.eventsExist(EventTagQuery().or(stranger)))

        val found = events.queryByTags(query)
        assertEquals(listOf<Class<*>>(StudentEnrolled::class.java, AssignmentSubmitted::class.java), found.map { it.data().javaClass })
        assertTrue(found[0].sequence() < found[1].sequence())

        // includeTags false is the same read
        assertEquals(found.map { it.sequence() }, events.queryByTags(query, false).map { it.sequence() })

        val aggregate = shouldNotBeNull(events.aggregateByTags(StudentCourseEnrollment::class.java, query))
        assertEquals("Alice", aggregate.studentName)
        assertEquals(listOf("HW1"), aggregate.assignments)

        assertNull(events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(stranger)))
    }

    @Test
    fun a_query_session_reads_tags_back_when_asked() {
        val studentId = StudentId(UUID.randomUUID())
        val courseId = CourseId(UUID.randomUUID())

        appendTaggedEvent(openSession(), UUID.randomUUID(), StudentEnrolled("Alice", "Math"), studentId, courseId)

        val events = resources.add(store.querySession()).events.queryByTags(EventTagQuery().or(studentId), true)

        assertEquals(
            setOf(EventTag(StudentId::class.java, studentId), EventTag(CourseId::class.java, courseId)),
            events.single().tags().toSet(),
        )
    }

    // ---- the boundary: read by its tags, appended to, and checked at the save ----

    private val studentId = StudentId(UUID.randomUUID())
    private val courseId = CourseId(UUID.randomUUID())
    private val ofTheStudent = EventTagQuery().or(studentId)

    private fun enroll(streamId: UUID = UUID.randomUUID(), student: StudentId = studentId, course: CourseId = courseId, name: String = "Alice") =
        appendTaggedEvent(openSession(), streamId, StudentEnrolled(name, "Math"), student, course)

    private fun boundary(session: DocumentSession, query: EventTagQuery = ofTheStudent): EventBoundary<StudentCourseEnrollment> =
        session.events.fetchForWritingByTags(StudentCourseEnrollment::class.java, query)

    private fun homework(session: DocumentSession, vararg tags: Any): Event<*> =
        session.events.buildEvent(AssignmentSubmitted("HW1", 95)).also { it.withTags(tags.asList()) }

    private fun conflicting(streamId: UUID) = appendTaggedEvent(openSession(), streamId, AssignmentSubmitted("HW-conflict", 50), studentId, courseId)

    private fun violationOf(session: DocumentSession): DcbConcurrencyException = assertThrows<DcbConcurrencyException> { session.saveChanges() }

    private fun theEventAt(query: EventTagQuery, which: (Any) -> Boolean): EventEnvelope<*> =
        openSession().events.queryByTags(query).single { which(it.data()) }

    private fun isTheConflict(data: Any) = data is AssignmentSubmitted && data.assignmentName == "HW-conflict"

    @Test
    fun can_fetch_for_writing_by_tags_with_identity_less_boundary_aggregate() {
        enroll()

        val session2 = openSession()
        val boundary = session2.events.fetchForWritingByTags(CourseLoad::class.java, ofTheStudent)

        assertEquals(1, shouldNotBeNull(boundary.aggregate()).enrollments)
        assertTrue(boundary.lastSeenSequence() > 0)

        boundary.appendOne(homework(session2, studentId, courseId))
        session2.saveChanges()

        val after = shouldNotBeNull(openSession().events.aggregateByTags(CourseLoad::class.java, ofTheStudent))
        assertEquals(1, after.enrollments)
        assertEquals(1, after.assignments)
    }

    @Test
    fun can_fetch_for_writing_by_tags_happy_path() {
        enroll()

        val session2 = openSession()
        val boundary = boundary(session2)
        val lastSequence = boundary.lastSeenSequence()

        boundary.appendOne(homework(session2, studentId, courseId))
        session2.saveChanges()

        assertEquals("Alice", shouldNotBeNull(boundary.aggregate()).studentName)
        assertEquals(1, boundary.events().size)
        assertTrue(lastSequence > 0)
    }

    /** The student's stream is stored under the tag's value, which is where the boundary routes its append. */
    @Test
    fun fetch_for_writing_appends_to_existing_tag_derived_stream_without_collision() {
        appendTaggedEvent(openSession(), studentId.value, StudentEnrolled("Alice", "Math"), studentId)

        val session2 = openSession()
        boundary(session2).appendOne(homework(session2, studentId))
        session2.saveChanges()

        assertTrue(openSession().events.queryByTags(ofTheStudent).any { it.data() is AssignmentSubmitted })
    }

    @Test
    fun fetch_for_writing_by_tags_detects_concurrency_violation() {
        val streamId = UUID.randomUUID()
        enroll(streamId)

        val session1 = openSession()
        val boundary = boundary(session1)

        // Another session appends a matching event before session 1 saves
        conflicting(streamId)

        boundary.appendOne(homework(session1, studentId, courseId))
        violationOf(session1)
    }

    @Test
    fun fetch_for_writing_by_tags_no_violation_when_unrelated_events_appended() {
        enroll()

        val session1 = openSession()
        val boundary = boundary(session1)

        // A different student's event must not conflict
        enroll(student = StudentId(UUID.randomUUID()), name = "Bob")

        boundary.appendOne(homework(session1, studentId, courseId))
        session1.saveChanges()
    }

    @Test
    fun fetch_for_writing_with_empty_result_still_enforces_consistency() {
        val session1 = openSession()
        val boundary = boundary(session1)

        assertNull(boundary.aggregate())
        assertEquals(0, boundary.events().size)
        assertEquals(0L, boundary.lastSeenSequence())

        enroll()

        boundary.appendOne(session1.events.buildEvent(StudentEnrolled("Alice", "Math")).withTag(studentId).withTag(courseId))
        violationOf(session1)
    }

    private fun batchedBoundary(session: DocumentSession): EventBoundary<StudentCourseEnrollment> {
        val batch = session.createBatchQuery()
        val boundary = batch.events.fetchForWritingByTags(StudentCourseEnrollment::class.java, ofTheStudent)
        batch.execute()
        return boundary.get()
    }

    @Test
    fun can_fetch_for_writing_by_tags_via_batch_query() {
        enroll()

        val session2 = openSession()
        val boundary = batchedBoundary(session2)
        assertEquals("Alice", shouldNotBeNull(boundary.aggregate()).studentName)
        assertEquals(1, boundary.events().size)
        assertTrue(boundary.lastSeenSequence() > 0)

        boundary.appendOne(homework(session2, studentId, courseId))
        session2.saveChanges()
    }

    @Test
    fun batch_query_fetch_for_writing_by_tags_detects_concurrency_violation() {
        val streamId = UUID.randomUUID()
        enroll(streamId)

        val session1 = openSession()
        val boundary = batchedBoundary(session1)

        conflicting(streamId)

        boundary.appendOne(homework(session1, studentId, courseId))
        violationOf(session1)
    }

    @Test
    fun fetch_for_writing_by_tags_throws_on_empty_query() {
        assertThrows<IllegalArgumentException> { boundary(openSession(), EventTagQuery()) }
    }

    @Test
    fun append_event_with_inferred_tags_from_properties() {
        enroll()

        val session2 = openSession()
        boundary(session2).appendOne(StudentGraded(studentId, courseId, 95))
        session2.saveChanges()

        val events = openSession().events.queryByTags(ofTheStudent)
        assertEquals(2, events.size)
        assertEquals(95, (events[1].data() as StudentGraded).grade)
    }

    @Test
    fun append_event_with_no_tags_and_no_inferable_properties_throws() {
        enroll()

        val boundary = boundary(openSession())

        assertThrows<IllegalStateException> { boundary.appendOne(SystemNotification("test")) }
    }

    @Test
    fun append_already_wrapped_event_with_explicit_tags_works() {
        enroll()

        val session2 = openSession()
        val boundary = boundary(session2)
        boundary.appendOne(session2.events.buildEvent(StudentGraded(studentId, courseId, 88)).withTag(studentId).withTag(courseId))

        session2.saveChanges()
    }

    /** The course bounds no aggregate in this configuration, so nothing routes the event and it starts a stream of its own. */
    @Test
    fun append_event_with_tag_having_no_aggregate_type_creates_new_stream(unrouted: ComplianceDcbUnroutedFixture) {
        use(unrouted)
        enroll()

        val session2 = openSession()
        val boundary = boundary(session2)
        boundary.appendOne(session2.events.buildEvent(StudentGraded(studentId, courseId, 90)).withTag(courseId))

        session2.saveChanges()
    }

    // ---- where the boundary moved (jasperfx#1316) ----

    @Test
    fun a_concurrency_violation_names_the_conflicting_sequence_and_event_type() {
        val streamId = UUID.randomUUID()
        enroll(streamId)

        val session1 = openSession()
        val boundary = boundary(session1)
        conflicting(streamId)
        boundary.appendOne(homework(session1, studentId, courseId))

        val violation = violationOf(session1)
        val conflicting = theEventAt(ofTheStudent, ::isTheConflict)

        assertEquals(boundary.lastSeenSequence(), violation.lastSeenSequence)
        assertEquals(conflicting.sequence(), violation.conflictingSequence)
        assertTrue(violation.conflictingSequence > violation.lastSeenSequence)
        assertEquals(conflicting.eventTypeName(), violation.conflictingEventType)

        // The message is all a dead letter keeps, so it has to carry the same facts
        val message = shouldNotBeNull(violation.message)
        assertTrue(message.contains("sequence ${conflicting.sequence()}"), message)
        assertTrue(message.contains(conflicting.eventTypeName()), message)
        assertTrue(message.contains("after sequence ${boundary.lastSeenSequence()}"), message)
    }

    @Test
    fun a_concurrency_violation_names_only_the_tags_that_moved() {
        enroll()

        // The boundary is the OR of a student and a course
        val session1 = openSession()
        val boundary = boundary(session1, EventTagQuery().or(studentId).or(courseId))

        // ...and only the course moves: another student enrolls in it
        enroll(student = StudentId(UUID.randomUUID()), name = "Bob")

        boundary.appendOne(homework(session1, studentId, courseId))

        val violation = violationOf(session1)
        assertEquals(listOf(EventTag(CourseId::class.java, courseId)), violation.conflictingTags)
        val message = shouldNotBeNull(violation.message)
        assertTrue(message.contains(courseId.value.toString()), message)
        assertFalse(message.contains(studentId.value.toString()), message)
    }

    @Test
    fun a_concurrency_violation_reports_the_first_conflicting_event_and_every_tag_that_moved() {
        enroll()

        val query = EventTagQuery().or(studentId).or(courseId)
        val session1 = openSession()
        val boundary = boundary(session1, query)

        // Two conflicting saves: first the course moves, then the student
        enroll(student = StudentId(UUID.randomUUID()), name = "Bob")
        appendTaggedEvent(openSession(), UUID.randomUUID(), AssignmentSubmitted("HW-late", 70), studentId)

        boundary.appendOne(homework(session1, studentId, courseId))

        val violation = violationOf(session1)
        val firstConflict = theEventAt(query) { it is StudentEnrolled && it.studentName == "Bob" }

        assertEquals(firstConflict.sequence(), violation.conflictingSequence)
        assertEquals(firstConflict.eventTypeName(), violation.conflictingEventType)
        assertEquals(
            setOf(EventTag(CourseId::class.java, courseId), EventTag(StudentId::class.java, studentId)), violation.conflictingTags.toSet(),
        )
        assertEquals(2, violation.conflictingTags.size)
    }

    @Test
    fun a_batched_boundary_violation_names_the_conflicting_sequence() {
        val streamId = UUID.randomUUID()
        enroll(streamId)

        val session1 = openSession()
        val boundary = batchedBoundary(session1)
        conflicting(streamId)
        boundary.appendOne(homework(session1, studentId, courseId))

        val violation = violationOf(session1)

        assertEquals(theEventAt(ofTheStudent, ::isTheConflict).sequence(), violation.conflictingSequence)
        assertEquals(listOf(EventTag(StudentId::class.java, studentId)), violation.conflictingTags)
    }

    @Test
    fun a_violation_of_an_empty_boundary_names_the_event_that_appeared() {
        // Nothing matches when the boundary is read
        val session1 = openSession()
        val boundary = boundary(session1)

        enroll()

        boundary.appendOne(homework(session1, studentId, courseId))

        val violation = violationOf(session1)
        val conflicting = theEventAt(ofTheStudent) { it is StudentEnrolled }

        assertEquals(conflicting.sequence(), violation.conflictingSequence)
        assertEquals(conflicting.eventTypeName(), violation.conflictingEventType)
        assertEquals(listOf(EventTag(StudentId::class.java, studentId)), violation.conflictingTags)
    }
}
