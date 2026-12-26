package net.jasperfx.marten.compliance

import java.util.UUID
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.compliance.fixture.ComplianceDcbConjoinedFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.fetchForWritingByTags
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The Dynamic Consistency Boundary under conjoined tenancy (jasperfx#1472): tag reads, the boundary and its conflict
 * check, each scoped to the session's tenant. Two tenants that share a tag value are the ordinary case, because a tag
 * is usually a business key. JasperFx.Events.ComplianceTests' `Suites/DcbConjoinedTenancyCompliance.cs` at JasperFx
 * 3.35.0.
 *
 * Its facts that tombstone or archive a stream, or assign tags to stored events, wait for the nodes that build those
 * calls, and so do the event and tag types only they use.
 */
class DcbConjoinedTenancyCompliance : EventStoreComplianceSuite<ComplianceDcbConjoinedFixture>(ComplianceDcbConjoinedFixture::class.java) {
    private val studentId = StudentId(UUID.randomUUID())
    private val courseId = CourseId(UUID.randomUUID())
    private val ofTheStudent: EventTagQuery get() = EventTagQuery().or(studentId)

    private fun open(tenantId: String): DocumentSession = resources.add(store.lightweightSession(tenantId))

    private fun tagged(session: DocumentSession, data: Any, vararg tags: Any): Event<*> =
        session.events.buildEvent(data).also { it.withTags(tags.asList()) }

    private fun append(tenantId: String, streamId: UUID, data: Any, vararg tags: Any) =
        open(tenantId).use { appendTaggedEvent(it, streamId, data, *tags) }

    private fun query(tenantId: String, query: EventTagQuery): List<EventEnvelope<*>> = open(tenantId).use { it.events.queryByTags(query) }

    private fun enrol(tenantId: String, studentName: String, assignment: String? = null) = open(tenantId).use { session ->
        val events = mutableListOf(tagged(session, StudentEnrolled(studentName, "Math"), studentId, courseId))
        if (assignment != null) events += tagged(session, AssignmentSubmitted(assignment, 90), studentId, courseId)
        session.events.append(UUID.randomUUID(), events)
        session.saveChanges()
    }

    private fun nameOf(event: EventEnvelope<*>): String = (event.data() as StudentEnrolled).studentName

    // ---- reads ----

    @Test
    fun tag_queries_are_isolated_by_tenant() {
        enrol(TENANT_A, "Alice")
        enrol(TENANT_B, "Bob")

        assertEquals("Alice", nameOf(query(TENANT_A, ofTheStudent).single()))
        assertEquals("Bob", nameOf(query(TENANT_B, ofTheStudent).single()))
    }

    @Test
    fun events_exist_is_isolated_by_tenant() {
        enrol(TENANT_A, "Alice")

        assertTrue(open(TENANT_A).events.eventsExist(ofTheStudent))
        assertFalse(open(TENANT_B).events.eventsExist(ofTheStudent))
    }

    @Test
    fun aggregate_by_tags_is_isolated_by_tenant() {
        enrol(TENANT_A, "Alice", "HW-A")
        enrol(TENANT_B, "Bob", "HW-B")

        val query = EventTagQuery().or(studentId).or(courseId)

        val aggA = shouldNotBeNull(open(TENANT_A).events.aggregateByTags(StudentCourseEnrollment::class.java, query))
        assertEquals("Alice", aggA.studentName)
        assertEquals(listOf("HW-A"), aggA.assignments)

        val aggB = shouldNotBeNull(open(TENANT_B).events.aggregateByTags(StudentCourseEnrollment::class.java, query))
        assertEquals("Bob", aggB.studentName)
        assertEquals(listOf("HW-B"), aggB.assignments)
    }

    @Test
    fun batched_tag_queries_are_isolated_by_tenant() {
        enrol(TENANT_A, "Alice", "HW-A")
        enrol(TENANT_B, "Bob", "HW-B")

        val batchA = open(TENANT_A).createBatchQuery()
        val eventsA = batchA.events.queryByTags(ofTheStudent)
        batchA.execute()

        assertEquals(2, eventsA.get().size)
        assertEquals("Alice", nameOf(eventsA.get()[0]))

        val batchB = open(TENANT_B).createBatchQuery()
        val enrollmentB = batchB.events.aggregateByTags(StudentCourseEnrollment::class.java, ofTheStudent)
        batchB.execute()

        assertEquals("Bob", shouldNotBeNull(enrollmentB.get()).studentName)
        assertEquals(listOf("HW-B"), shouldNotBeNull(enrollmentB.get()).assignments)
    }

    // ---- the boundary ----

    @Test
    fun fetch_for_writing_by_tags_is_isolated_by_tenant() {
        enrol(TENANT_A, "Alice")

        val boundary = open(TENANT_B).events.fetchForWritingByTags<StudentCourseEnrollment>(ofTheStudent)

        assertNull(boundary.aggregate())
        assertEquals(0, boundary.events().size)
    }

    @Test
    fun another_tenants_append_under_the_same_tag_is_not_a_conflict() {
        enrol(TENANT_A, "Alice")

        val a = open(TENANT_A)
        val boundary = a.events.fetchForWritingByTags<StudentCourseEnrollment>(ofTheStudent)

        // Tenant B appends with the same tag: not visible to tenant A's boundary
        enrol(TENANT_B, "Bob")

        boundary.appendOne(tagged(a, AssignmentSubmitted("HW1", 90), studentId, courseId))
        a.saveChanges()
    }

    @Test
    fun the_same_tenants_append_under_the_tag_is_a_conflict() {
        val streamA = UUID.randomUUID()
        append(TENANT_A, streamA, StudentEnrolled("Alice", "Math"), studentId, courseId)

        val session1 = open(TENANT_A)
        val boundary = session1.events.fetchForWritingByTags<StudentCourseEnrollment>(ofTheStudent)

        append(TENANT_A, streamA, AssignmentSubmitted("HW-conflict", 50), studentId, courseId)

        boundary.appendOne(tagged(session1, AssignmentSubmitted("HW1", 90), studentId, courseId))
        assertThrows<DcbConcurrencyException> { session1.saveChanges() }
    }

    private companion object {
        const val TENANT_A = "acme"
        const val TENANT_B = "globex"
    }
}
