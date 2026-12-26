package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventTag
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.compliance.fixture.ComplianceDcbDiscoveredFixture
import net.jasperfx.marten.compliance.fixture.ComplianceDcbFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.projections.Aggregate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

// Strong-typed tag identifiers
data class StudentId(val value: UUID)

data class CourseId(val value: UUID)

data class StudentEnrolled(val studentName: String, val courseName: String)

data class AssignmentSubmitted(val assignmentName: String, val score: Int)

data class StudentDropped(val reason: String)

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
}
