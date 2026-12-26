package net.jasperfx.marten.compliance

import java.util.UUID
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.DcbTag
import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventTag
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.compliance.fixture.ComplianceDcbTagAttributeFixture
import net.jasperfx.marten.compliance.fixture.ComplianceDcbTagDiscoveredFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.fetchForWritingByTags
import net.jasperfx.projections.Aggregate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

data class RosterStudentId(val value: UUID)

data class RosterCourseId(val value: UUID)

data class RosterTermId(val value: UUID)

/** The event declares its own tags: no `withTag()` call, no tag rule. */
data class RosterUpdated(@DcbTag val student: RosterStudentId, @DcbTag val course: RosterCourseId, val note: String)

/** A `@DcbTag` member that may be null, in which case the event carries no tag of its type. */
data class RosterNoteAdded(@DcbTag val course: RosterCourseId?, val note: String)

/** A base type declaring the tag, inherited by [RosterSeatReserved]. */
abstract class RosterCourseEvent(@DcbTag val course: RosterCourseId)

class RosterSeatReserved(course: RosterCourseId, val seats: Int) : RosterCourseEvent(course)

/** A `@DcbTag` field rather than a property with a getter. */
class RosterStudentFlagged {
    @JvmField @field:DcbTag var student: RosterStudentId? = null
    var reason: String = ""
}

/** A tag type the `@DcbTag` suite never registers. */
data class RosterSectionId(val value: UUID)

data class RosterSectionMoved(@DcbTag val section: RosterSectionId, val room: String)

data class RosterAnnouncement(val text: String)

// jasperfx#1451: a tag type nothing registers; discovery finds it on the @DcbTag member of a known event type
data class RosterWingId(val value: UUID)

data class RosterWingAssigned(@DcbTag val wing: RosterWingId, val room: String)

@Aggregate
class RosterWingLoad {
    var assignments: Int = 0

    fun apply(@Suppress("UNUSED_PARAMETER") e: RosterWingAssigned) { assignments++ }
}

/** The boundary aggregate the `@DcbTag` suite fetches for writing. */
@Aggregate
class RosterLoad {
    var updates: Int = 0
    var seats: Int = 0

    fun apply(@Suppress("UNUSED_PARAMETER") e: RosterUpdated) { updates++ }

    fun apply(e: RosterSeatReserved) { seats += e.seats }
}

/**
 * `@DcbTag` (jasperfx#1342): an event type declares its own DCB tags on its members, and the shared
 * `EventRegistry.applyEventTags` turns them into tags wherever the event is built. JasperFx.Events.ComplianceTests'
 * `Suites/DcbTagAttributeCompliance.cs` at JasperFx 3.35.0. Also pins the rule the shared code applies to every tag
 * source: a tag of a type the store never registered is refused, one given by `withTag` too (marten#6226).
 *
 * C#'s `[BoundaryAggregate]` is `@Aggregate` here, the JVM's declaration of an aggregate that has no id.
 */
class DcbTagAttributeCompliance : EventStoreComplianceSuite<ComplianceDcbTagAttributeFixture>(ComplianceDcbTagAttributeFixture::class.java) {
    private fun query(tag: Any): List<EventEnvelope<*>> = openSession().events.queryByTags(EventTagQuery().or(tag))

    private fun append(vararg events: Any) {
        openSession().use { session ->
            for (event in events) session.events.startStream(UUID.randomUUID(), event)
            session.saveChanges()
        }
    }

    @Test
    fun dcb_tag_members_tag_an_ordinary_append() {
        val student = RosterStudentId(UUID.randomUUID())
        val course = RosterCourseId(UUID.randomUUID())

        openSession().use { session ->
            val stream = UUID.randomUUID()
            session.events.startStream(stream, RosterUpdated(student, course, "enrolled"))
            session.saveChanges()

            session.events.append(stream, RosterUpdated(student, course, "moved seat"))
            session.saveChanges()
        }

        assertEquals(2, query(student).size)
        assertEquals(2, query(course).size)
    }

    @Test
    fun an_envelope_built_first_carries_the_tags() {
        val student = RosterStudentId(UUID.randomUUID())
        val course = RosterCourseId(UUID.randomUUID())

        val built = openSession().events.buildEvent(RosterUpdated(student, course, "built"))

        assertTrue(built.tags().contains(EventTag(RosterStudentId::class.java, student)))
        assertTrue(built.tags().contains(EventTag(RosterCourseId::class.java, course)))
    }

    @Test
    fun a_null_member_adds_no_tag() {
        val course = RosterCourseId(UUID.randomUUID())

        append(RosterNoteAdded(null, "no course yet"), RosterNoteAdded(course, "for the course"))

        assertEquals("for the course", (query(course).single().data() as RosterNoteAdded).note)
    }

    @Test
    fun an_explicit_tag_wins_over_the_member() {
        val student = RosterStudentId(UUID.randomUUID())
        val declared = RosterCourseId(UUID.randomUUID())
        val overridden = RosterCourseId(UUID.randomUUID())

        val explicitly = Event.of(RosterUpdated(student, declared, "transfer"))
        explicitly.withTag(overridden)

        append(explicitly)

        assertEquals(1, query(overridden).size)
        assertEquals(0, query(declared).size)

        // ...and the member of the other tag type still lands
        assertEquals(1, query(student).size)
    }

    @Test
    fun a_member_declared_on_a_base_type_tags_the_derived_event() {
        val course = RosterCourseId(UUID.randomUUID())

        append(RosterSeatReserved(course, 3))

        assertEquals(3, (query(course).single().data() as RosterSeatReserved).seats)
    }

    @Test
    fun a_field_can_carry_the_tag() {
        val student = RosterStudentId(UUID.randomUUID())

        append(RosterStudentFlagged().also { it.student = student; it.reason = "late" })

        assertEquals(1, query(student).size)
    }

    @Test
    fun a_dcb_tag_member_type_is_discovered_without_registering_it(discovered: ComplianceDcbTagDiscoveredFixture) {
        use(discovered)

        val wing = RosterWingId(UUID.randomUUID())
        append(RosterWingAssigned(wing, "101"), RosterWingAssigned(RosterWingId(UUID.randomUUID()), "102"))

        val registration = shouldNotBeNull(store.events.registry.findTagType(RosterWingId::class.java))
        assertEquals(UUID::class.java, registration.simpleType())
        assertNull(registration.aggregateType())

        assertEquals(listOf<Any>(RosterWingAssigned(wing, "101")), query(wing).map { it.data() })

        val session = openSession()
        val boundary = session.events.fetchForWritingByTags<RosterWingLoad>(EventTagQuery().or(wing))
        assertEquals(1, shouldNotBeNull(boundary.aggregate()).assignments)

        boundary.appendOne(RosterWingAssigned(wing, "103"))
        session.saveChanges()

        assertEquals(2, query(wing).size)
    }

    @Test
    fun a_member_of_an_unregistered_tag_type_is_refused() {
        val ex = assertThrows<IllegalStateException> { append(RosterSectionMoved(RosterSectionId(UUID.randomUUID()), "B-12")) }

        assertTrue(ex.message!!.contains("not a registered tag type"), ex.message)
        assertTrue(ex.message!!.contains("RosterSectionId"), ex.message)
    }

    /**
     * marten#6226: a store that does not know a tag type drops the tag on write, so a projection grouping by it builds
     * from the in-memory tag inline and from nothing async. The shared code refuses it when the event is built.
     */
    @Test
    fun an_explicit_tag_of_an_unregistered_tag_type_is_refused() {
        val ex = assertThrows<IllegalStateException> {
            openSession().use { session ->
                val announcement = session.events.buildEvent(RosterAnnouncement("room change"))
                announcement.withTag(RosterSectionId(UUID.randomUUID()))

                session.events.startStream(UUID.randomUUID(), announcement)
                session.saveChanges()
            }
        }

        assertTrue(ex.message!!.contains("not a registered tag type"), ex.message)
        assertTrue(ex.message!!.contains("RosterSectionId"), ex.message)
    }

    @Test
    fun a_boundary_appends_by_the_declared_tags() {
        val course = RosterCourseId(UUID.randomUUID())
        val query = EventTagQuery().or(course)

        append(RosterSeatReserved(course, 2))

        val session = openSession()
        val boundary = session.events.fetchForWritingByTags<RosterLoad>(query)
        assertEquals(2, shouldNotBeNull(boundary.aggregate()).seats)

        // No withTag, and nothing to infer from: the declared tags are what the boundary appends by
        boundary.appendOne(RosterUpdated(RosterStudentId(UUID.randomUUID()), course, "joined"))
        session.saveChanges()

        val load = shouldNotBeNull(openSession().events.aggregateByTags(RosterLoad::class.java, query))
        assertEquals(2, load.seats)
        assertEquals(1, load.updates)
    }

    @Test
    fun a_declared_tag_is_part_of_the_consistency_boundary() {
        val course = RosterCourseId(UUID.randomUUID())

        val session1 = openSession()
        val boundary = session1.events.fetchForWritingByTags<RosterLoad>(EventTagQuery().or(course))

        // Someone else reserves a seat in the course, tagged only by its @DcbTag member
        append(RosterSeatReserved(course, 1))

        boundary.appendOne(RosterSeatReserved(course, 1))

        assertThrows<DcbConcurrencyException> { session1.saveChanges() }
    }

    @Test
    fun declared_tags_compose_with_tag_rules() {
        val ruleCourse = RosterCourseId(UUID.randomUUID())
        val term = RosterTermId(UUID.randomUUID())

        useStoreOf(fixture) { events ->
            // A rule of a tag type the event already declares is left alone...
            events.tagWith(RosterUpdated::class.java) { ruleCourse }

            // ...and one of another tag type adds to it
            events.tagEventsBy { data -> if (data is RosterUpdated) listOf(term) else null }
        }

        val student = RosterStudentId(UUID.randomUUID())
        val course = RosterCourseId(UUID.randomUUID())

        append(RosterUpdated(student, course, "composed"))

        assertEquals(1, query(course).size)
        assertEquals(0, query(ruleCourse).size)
        assertEquals(1, query(term).size)
        assertEquals(1, query(student).size)
    }
}
