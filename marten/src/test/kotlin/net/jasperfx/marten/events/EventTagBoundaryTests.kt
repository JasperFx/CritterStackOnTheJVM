package net.jasperfx.marten.events

import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventTag
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.orOf
import net.jasperfx.events.tags.EventBoundary
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionHandler
import net.jasperfx.marten.compliance.AssignmentSubmitted
import net.jasperfx.marten.compliance.CourseId
import net.jasperfx.marten.compliance.StudentCourseEnrollment
import net.jasperfx.marten.compliance.StudentDropped
import net.jasperfx.marten.compliance.StudentEnrolled
import net.jasperfx.marten.compliance.StudentId
import net.jasperfx.marten.registerTagType
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.weasel.CallerOwnedTransaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class EnrolleeId(val value: UUID)

data class ProgramId(val value: UUID)

data class Enrolled(val name: String)

data class ProgressRecorded(val milestone: String)

/** An aggregate of a boundary alone: no id, and no stream it belongs to. */
@Aggregate
class SubscriptionState {
    var enrollmentCount: Int = 0
    var progressCount: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: Enrolled) { enrollmentCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: ProgressRecorded) { progressCount++ }
}

/**
 * `fetchForWritingByTags` and the check its save makes (#51), in `events_tag_boundaries` and
 * `events_tag_boundaries_quick`. What a conflict is, and the races, are `DcbAppendConditionCompliance`'s.
 *
 * Marten's tests ported here, by their names (Marten 10.7.0, `src/EventSourcingTests/Dcb`), each on tag tables:
 *
 * - `Bug_4591_truly_concurrent_dcb_tag_appends_both_commit.cs`: 1 of 1.
 * - `Bug_5264_boundary_aggregate_leaves_no_document_mapping.cs`: 3 of 3.
 * - `Bug_5887_boundary_check_does_not_bump_what_it_reads.cs`: 1 of 1.
 * - `Bug_6035_tombstone_erases_dcb_tag_values.cs`: the two facts about a boundary that found no row, with a deleted
 *   stream for a tombstoned one.
 * - `Bug_6078_operations_move_dcb_tag_versions.cs`: `a_boundary_that_read_a_deleted_stream_conflicts`.
 * - `Bug_6314_dcb_reads_leave_skipped_events_out.cs`: the fifth, which fetches a boundary.
 * - `auto_discover_tag_types_from_projections.cs`: `auto_discovered_tag_type_works_for_fetch_for_writing`.
 * - `dcb_boundary_aggregate_fetch_for_writing_tests.cs`: 2 of 2.
 * - `dcb_boundary_append_stream_routing.cs`: 2 of 2.
 * - `dcb_conflict_scope_by_event_type.cs`: 4 of 5; the `HStore` rows are not here.
 * - `dcb_diagnostics_across_storage_modes.cs`: the three about a lost boundary.
 * - `dcb_noop_boundary_tag_version_tests.cs`: the one that reads the version rows; the others are the shared suite's.
 * - `dcb_staggered_concurrent_append_tests.cs`: 2 of 2, 50 rounds for Marten's 200.
 */
abstract class EventTagBoundaryTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun enrollments(
        scope: DcbConflictScope? = null, tenancy: TenancyStyle = TenancyStyle.SINGLE, forAggregate: Boolean = true, cleanAll: Boolean = true,
    ): DocumentStore = storeOptions(cleanAll) { options ->
        options.resilience { it.writeMaxAttempts(1) }
        options.events { events ->
            events.tenancyStyle(tenancy)
            if (scope != null) events.dcbConflictScope(scope)
            events.addEventTypes(listOf(StudentEnrolled::class.java, AssignmentSubmitted::class.java, StudentDropped::class.java))
            events.registerTagType(StudentId::class.java, "student") { if (forAggregate) it.forAggregate(StudentCourseEnrollment::class.java) }
            events.registerTagType(CourseId::class.java, "course") { if (forAggregate) it.forAggregate(StudentCourseEnrollment::class.java) }
        }
    }

    private fun subscriptions(identity: StreamIdentity = StreamIdentity.AS_GUID): DocumentStore = storeOptions { options ->
        options.events { events ->
            events.streamIdentity(identity).addEventTypes(listOf(Enrolled::class.java, ProgressRecorded::class.java))
            events.registerTagType(EnrolleeId::class.java, "enrollee") { it.forAggregate(SubscriptionState::class.java) }
            events.registerTagType(ProgramId::class.java, "program") { it.forAggregate(SubscriptionState::class.java) }
        }
    }

    private fun tagged(session: DocumentSession, data: Any, vararg tags: Any): Event<*> =
        session.events.buildEvent(data).also { it.withTags(tags.asList()) }

    private fun open(tenant: String? = null, from: DocumentStore = store) =
        if (tenant == null) from.lightweightSession() else from.lightweightSession(tenant)

    /** An append outside any boundary; the stored event, with its sequence. */
    private fun append(data: Any, vararg tags: Any, tenant: String? = null, from: DocumentStore = store): Event<*> = open(tenant, from).use {
        val event = tagged(it, data, *tags)
        it.events.append(UUID.randomUUID(), event)
        it.saveChanges()
        it.events.load(event.id()) as Event<*>
    }

    private fun boundary(session: DocumentSession, query: EventTagQuery): EventBoundary<StudentCourseEnrollment> =
        session.events.fetchForWritingByTags(query)

    private fun conflictOf(session: DocumentSession): DcbConcurrencyException =
        assertThrows(DcbConcurrencyException::class.java) { session.saveChanges() }

    private fun version(tagTable: String, value: Any): Long? =
        rows.select("version", "mt_dcb_tag_version", "where tag_table = ? and tag_value = ?", tagTable, value.toString()).singleOrNull()?.get(0) as Long?

    private fun <T> inParallel(count: Int, body: (Int) -> T): List<T> = Executors.newVirtualThreadPerTaskExecutor().use { threads ->
        (0 until count).map { i -> threads.submit(Callable { body(i) }) }.map { it.get(120, TimeUnit.SECONDS) }
    }

    // =========== Marten: Bug_4591_truly_concurrent_dcb_tag_appends_both_commit.cs

    @Test
    fun truly_concurrent_appends_sharing_a_tag_serialize_to_one_winner() {
        enrollments(tenancy = TenancyStyle.CONJOINED)
        val racers = 8
        val course = CourseId(UUID.randomUUID())
        append(StudentEnrolled("Seed", "Math"), StudentId(UUID.randomUUID()), course, tenant = "acme")

        val allFetched = CountDownLatch(racers)
        val outcomes = inParallel(racers) { i ->
            open("acme").use { session ->
                val boundary = boundary(session, EventTagQuery().or(course))
                allFetched.countDown()
                check(allFetched.await(30, TimeUnit.SECONDS))
                boundary.appendOne(tagged(session, AssignmentSubmitted("HW-$i", 80 + i), StudentId(UUID.randomUUID()), course))
                try { session.saveChanges(); null } catch (e: Exception) { e }
            }
        }

        assertEquals(1, outcomes.count { it == null })
        assertEquals(racers - 1, outcomes.count { it is DcbConcurrencyException }, outcomes.toString())
    }

    // =========== Marten: Bug_5264_boundary_aggregate_leaves_no_document_mapping.cs

    private fun fetchTheBoundaryAggregate() = store.lightweightSession().use {
        it.events.fetchForWritingByTags<SubscriptionState>(EventTagQuery().or(EnrolleeId(UUID.randomUUID())))
    }

    @Test
    fun full_schema_operations_still_work_after_a_boundary_aggregate_fetch() {
        subscriptions()
        fetchTheBoundaryAggregate()

        store.advanced.clean.deleteAllDocuments()
        store.advanced.clean.deleteAllEventData()
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun repeated_fetches_do_not_break_a_later_reset() {
        subscriptions()
        repeat(3) {
            fetchTheBoundaryAggregate()
            store.advanced.clean.deleteAllDocuments()
            store.advanced.clean.deleteAllEventData()
        }
    }

    @Test
    fun no_document_table_is_generated_for_the_boundary_aggregate() {
        subscriptions()
        fetchTheBoundaryAggregate()
        store.storage.applyAllConfiguredChangesToDatabase()

        assertNull(rows.columnType("mt_doc_subscriptionstate", "id"))
    }

    // =========== Marten: Bug_5887_boundary_check_does_not_bump_what_it_reads.cs

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun the_check_leaves_the_version_of_a_row_it_only_read_alone(rowExists: Boolean) {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        if (rowExists) append(StudentEnrolled("Alice", "Math"), student)
        store.storage.applyAllConfiguredChangesToDatabase()
        val before = version("student", student.value) ?: 0L

        store.lightweightSession().use { session ->
            boundary(session, EventTagQuery().or(student)).appendOne(tagged(session, AssignmentSubmitted("HW1", 1), course))
            session.saveChanges()
        }

        assertEquals(before, version("student", student.value) ?: 0L)
        assertTrue(version("course", course.value)!! > 0)
    }

    // =========== Marten: Bug_6035_tombstone_erases_dcb_tag_values.cs, Bug_6078_operations_move_dcb_tag_versions.cs

    @ParameterizedTest
    @EnumSource(DcbConflictScope::class)
    fun a_boundary_that_read_a_deleted_stream_conflicts(scope: DcbConflictScope) {
        enrollments(scope)
        val course = CourseId(UUID.randomUUID())
        val doomed = append(StudentEnrolled("Alice", "Math"), course)

        store.lightweightSession().use { session ->
            val boundary = boundary(session, EventTagQuery().orOf<StudentEnrolled>(course))
            store.advanced.clean.deleteSingleEventStream(doomed.streamId())
            boundary.appendOne(tagged(session, AssignmentSubmitted("HW1", 1), course))

            // The event is gone, so there is none to name
            assertNull(conflictOf(session).conflictingSequence)
        }
    }

    /** Events under a tag nothing recorded a version for: they were stored before the version table was. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun a_boundary_that_captured_0_over_events_loses_when_they_are_gone(gone: Boolean) {
        enrollments()
        val course = CourseId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), course)
        val doomed = append(StudentEnrolled("Bob", "Math"), course)
        assertTrue(rows.delete("mt_dcb_tag_version", "") > 0)

        store.lightweightSession().use { session ->
            val boundary = boundary(session, EventTagQuery().or(course))
            assertEquals(2, boundary.events().size)
            if (gone) {
                rows.delete("mt_event_tag_course", "where seq_id = ?", doomed.sequence())
                rows.delete("mt_events", "where seq_id = ?", doomed.sequence())
            }
            boundary.appendOne(tagged(session, AssignmentSubmitted("HW1", 1), course))
            if (gone) conflictOf(session) else session.saveChanges()
        }
    }

    // =========== Marten: Bug_6314_dcb_reads_leave_skipped_events_out.cs

    @Test
    fun fetch_for_writing_by_tags_does_not_fold_skipped_events_and_can_still_save() {
        enrollments()
        val course = CourseId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), course)
        val bad = append(AssignmentSubmitted("poison", 0), course)
        assertEquals(1, rows.update("mt_events", "is_skipped = true", "where seq_id = ?", bad.sequence()))
        // no version row: the save counts the events again, and must leave the skipped one out there too
        rows.delete("mt_dcb_tag_version", "")

        store.lightweightSession().use { session ->
            val boundary = boundary(session, EventTagQuery().or(course))
            assertTrue(boundary.events().single().data() is StudentEnrolled)
            assertEquals(emptyList<String>(), boundary.aggregate()!!.assignments)

            boundary.appendOne(tagged(session, AssignmentSubmitted("good", 10), course))
            session.saveChanges()
        }
    }

    // =========== Marten: auto_discover_tag_types_from_projections.cs

    @Test
    fun auto_discovered_tag_type_works_for_fetch_for_writing() {
        storeOptions { options -> options.projections { it.snapshot(TicketSummary::class.java, SnapshotLifecycle.INLINE) } }
        val ticket = TicketId(UUID.randomUUID())
        append(TicketOpened("Add feature"), ticket)

        val boundary = session.events.fetchForWritingByTags<TicketSummary>(EventTagQuery().or(ticket))

        assertEquals("Add feature", boundary.aggregate()!!.title)
        assertEquals(1, boundary.events().size)
    }

    // =========== Marten: dcb_boundary_aggregate_fetch_for_writing_tests.cs

    @Test
    fun fetch_for_writing_by_tags_works_for_pure_boundary_aggregate() {
        subscriptions(StreamIdentity.AS_STRING)
        val enrollee = EnrolleeId(UUID.randomUUID())
        session.events.append(UUID.randomUUID().toString(), tagged(session, Enrolled("Alice"), enrollee, ProgramId(UUID.randomUUID())))
        session.events.append(UUID.randomUUID().toString(), tagged(session, ProgressRecorded("Module 1"), enrollee))
        session.saveChanges()

        val boundary = session.events.fetchForWritingByTags<SubscriptionState>(EventTagQuery().or(enrollee))

        assertEquals(1, boundary.aggregate()!!.enrollmentCount)
        assertEquals(1, boundary.aggregate()!!.progressCount)
        assertEquals(2, boundary.events().size)

        // ...and a string store routes an append to the stream the tag's text names
        boundary.appendOne(tagged(session, ProgressRecorded("Module 2"), enrollee))
        session.saveChanges()
        assertEquals(1, session.events.fetchStream(enrollee.value.toString()).size)
    }

    @Test
    fun fetch_for_writing_by_tags_works_with_default_guid_stream_identity() {
        subscriptions()
        val enrollee = EnrolleeId(UUID.randomUUID())
        append(Enrolled("Bob"), enrollee)

        assertEquals(1, session.events.fetchForWritingByTags<SubscriptionState>(EventTagQuery().or(enrollee)).aggregate()!!.enrollmentCount)
    }

    // =========== Marten: dcb_boundary_append_stream_routing.cs

    private fun appendTwoThroughBoundaries(student: StudentId, course: CourseId) {
        for (assignment in listOf("HW1", "HW2")) store.lightweightSession().use { session ->
            boundary(session, EventTagQuery().or(student)).appendOne(tagged(session, AssignmentSubmitted(assignment, 90), course, student))
            session.saveChanges()
        }
    }

    private fun studentsAndUnroutedCourses(forAggregate: Boolean) = storeOptions { options ->
        options.events { events ->
            events.addEventTypes(listOf(StudentEnrolled::class.java, AssignmentSubmitted::class.java))
            events.registerTagType(StudentId::class.java, "student") { if (forAggregate) it.forAggregate(StudentCourseEnrollment::class.java) }
            events.registerTagType<CourseId>("course")
        }
    }

    @Test
    fun with_for_aggregate_the_tag_value_is_the_stream() {
        studentsAndUnroutedCourses(forAggregate = true)
        val student = StudentId(UUID.randomUUID())
        appendTwoThroughBoundaries(student, CourseId(UUID.randomUUID()))

        val events = session.events.queryByTags(EventTagQuery().or(student))
        assertEquals(listOf(student.value, student.value), events.map { it.streamId() })

        val state = session.events.fetchStreamState(student.value)!!
        assertEquals(2L, state.version())
        assertEquals(StudentCourseEnrollment::class.java, state.aggregateType())
    }

    @Test
    fun without_for_aggregate_each_event_gets_its_own_stream_and_tag_reads_still_work() {
        studentsAndUnroutedCourses(forAggregate = false)
        val student = StudentId(UUID.randomUUID())
        appendTwoThroughBoundaries(student, CourseId(UUID.randomUUID()))

        val events = session.events.queryByTags(EventTagQuery().or(student))
        assertEquals(2, events.map { it.streamId() }.toSet().size)
        assertTrue(events.all { it.streamId() != student.value && it.version() == 1L })
        val aggregate = session.events.aggregateByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(student))!!
        assertEquals(listOf("HW1", "HW2"), aggregate.assignments)
    }

    // =========== Marten: dcb_conflict_scope_by_event_type.cs

    @ParameterizedTest
    @CsvSource("TAG_VALUE, true", "TAG_VALUE_RECORDING_EVENT_TYPES, true", "TAG_VALUE_AND_EVENT_TYPE, false")
    fun an_event_of_a_type_the_condition_does_not_name(scope: DcbConflictScope, conflicts: Boolean) {
        enrollments(scope)
        val course = CourseId(UUID.randomUUID())
        store.lightweightSession().use { session ->
            val boundary = boundary(session, EventTagQuery().orOf<StudentEnrolled>(course))
            append(AssignmentSubmitted("elsewhere", 1), course)
            boundary.appendOne(tagged(session, StudentEnrolled("Alice", "Math"), course))
            if (conflicts) conflictOf(session) else session.saveChanges()
        }
    }

    @ParameterizedTest
    @EnumSource(DcbConflictScope::class)
    fun an_event_of_a_type_the_condition_names_still_conflicts(scope: DcbConflictScope) {
        enrollments(scope)
        val course = CourseId(UUID.randomUUID())
        store.lightweightSession().use { session ->
            val boundary = boundary(session, EventTagQuery().orOf<StudentEnrolled>(course))
            append(StudentEnrolled("elsewhere", "Math"), course)
            boundary.appendOne(tagged(session, StudentEnrolled("Alice", "Math"), course))
            conflictOf(session)
        }
    }

    /** A decision on a store that checks event types, over an append by a store of [scope] on the same schema. */
    private fun appendedByANodeOf(scope: DcbConflictScope, save: (DocumentSession) -> Unit) {
        val checking = enrollments(DcbConflictScope.TAG_VALUE_AND_EVENT_TYPE)
        checking.storage.applyAllConfiguredChangesToDatabase()
        val other = enrollments(scope, cleanAll = false)
        val course = CourseId(UUID.randomUUID())
        open(from = checking).use { session ->
            val boundary = boundary(session, EventTagQuery().orOf<StudentEnrolled>(course))
            append(StudentEnrolled("elsewhere", "Math"), course, from = other)
            boundary.appendOne(tagged(session, StudentEnrolled("Alice", "Math"), course))
            save(session)
        }
    }

    @Test
    fun a_node_checking_event_types_sees_appends_from_a_node_recording_them() =
        appendedByANodeOf(DcbConflictScope.TAG_VALUE_RECORDING_EVENT_TYPES) { conflictOf(it) }

    /** Why the step between the two scopes exists: a node on `TAG_VALUE` records nothing a node checking types would see. */
    @Test
    fun skipping_the_rollout_step_misses_a_conflict() = appendedByANodeOf(DcbConflictScope.TAG_VALUE) { it.saveChanges() }

    // =========== Marten: dcb_diagnostics_across_storage_modes.cs

    @ParameterizedTest
    @EnumSource(TenancyStyle::class, names = ["SINGLE", "CONJOINED"])
    fun a_lost_boundary_names_the_tag_that_moved_and_the_event_that_moved_it(tenancy: TenancyStyle) {
        enrollments(tenancy = tenancy)
        val tenant = "tenant-a"
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), student, course, tenant = tenant)

        open(tenant).use { session ->
            val boundary = boundary(session, EventTagQuery().or(student).or(course))
            val conflicting = append(StudentEnrolled("Bob", "Math"), StudentId(UUID.randomUUID()), course, tenant = tenant)
            boundary.appendOne(tagged(session, AssignmentSubmitted("HW1", 95), student))

            val violation = conflictOf(session)
            assertEquals(boundary.lastSeenSequence(), violation.lastSeenSequence)
            assertEquals(conflicting.sequence(), violation.conflictingSequence)
            assertEquals("student_enrolled", violation.conflictingEventType)
            assertEquals(listOf(EventTag(CourseId::class.java, course)), violation.conflictingTags)
            assertTrue(violation.message!!.contains(course.value.toString()), violation.message)
            assertFalse(violation.message!!.contains(student.value.toString()), violation.message)
            assertTrue(violation.message!!.contains("sequence ${conflicting.sequence()}"), violation.message)
        }
    }

    @Test
    fun another_tenants_append_is_never_named_as_the_conflict() {
        enrollments(tenancy = TenancyStyle.CONJOINED)
        val course = CourseId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), course, tenant = "tenant-a")

        open("tenant-a").use { session ->
            val boundary = boundary(session, EventTagQuery().or(course))
            append(StudentEnrolled("Other", "Math"), course, tenant = "tenant-b")
            val conflicting = append(StudentEnrolled("Bob", "Math"), course, tenant = "tenant-a")
            boundary.appendOne(tagged(session, AssignmentSubmitted("HW1", 95), course))

            assertEquals(conflicting.sequence(), conflictOf(session).conflictingSequence)
        }
    }

    @Test
    fun scoped_by_event_type_names_the_event_of_that_type() {
        enrollments(DcbConflictScope.TAG_VALUE_AND_EVENT_TYPE)
        val course = CourseId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), course)

        store.lightweightSession().use { session ->
            val boundary = boundary(session, EventTagQuery().orOf<StudentEnrolled>(course))
            append(AssignmentSubmitted("noise", 1), course)
            val conflicting = append(StudentEnrolled("Bob", "Math"), course)
            boundary.appendOne(tagged(session, StudentEnrolled("Carol", "Math"), course))

            val violation = conflictOf(session)
            assertEquals(conflicting.sequence(), violation.conflictingSequence)
            assertEquals("student_enrolled", violation.conflictingEventType)
            assertEquals(listOf(EventTag(CourseId::class.java, course)), violation.conflictingTags)
        }
    }

    // =========== Marten: dcb_noop_boundary_tag_version_tests.cs

    @Test
    fun a_session_that_appends_nothing_leaves_the_tag_version_row_alone() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), student)
        val before = version("student", student.value)
        assertNotNull(before)

        store.lightweightSession().use { session ->
            boundary(session, EventTagQuery().or(student))
            session.saveChanges()
        }

        assertEquals(before, version("student", student.value))
    }

    // =========== Marten: dcb_staggered_concurrent_append_tests.cs

    /** 24 sessions that check before they enroll, nothing holding them together: never more than one enrolls. */
    private fun raceToEnroll(seed: Boolean) {
        subscriptions()
        repeat(50) {
            val program = ProgramId(UUID.randomUUID())
            if (seed) store.lightweightSession().use { session ->
                session.events.fetchForWritingByTags<SubscriptionState>(EventTagQuery().or(program))
                    .appendOne(tagged(session, ProgressRecorded("kickoff"), EnrolleeId(UUID.randomUUID()), program))
                session.saveChanges()
            }

            inParallel(24) {
                store.lightweightSession().use { session ->
                    val boundary = session.events.fetchForWritingByTags<SubscriptionState>(EventTagQuery().or(program))
                    if ((boundary.aggregate()?.enrollmentCount ?: 0) == 0) {
                        boundary.appendOne(tagged(session, Enrolled("Student"), EnrolleeId(UUID.randomUUID()), program))
                        try { session.saveChanges() } catch (_: DcbConcurrencyException) { }
                    }
                }
            }

            assertEquals(1, session.events.queryByTags(EventTagQuery().orOf<Enrolled>(program)).size)
        }
    }

    @Test
    fun first_appends_to_a_shared_tag_serialize_to_one_winner() = raceToEnroll(seed = false)

    @Test
    fun appends_at_an_existing_version_serialize_to_one_winner() = raceToEnroll(seed = true)

    // =========== the JVM's own: what a call costs, a save that lost, and the transactions of others

    @Test
    fun a_fetch_is_one_round_trip_and_the_check_adds_none() {
        enrollments()
        store.storage.applyAllConfiguredChangesToDatabase()
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), student, course)
        val query = EventTagQuery().or(student).or(StudentEnrolled::class.java, course)

        store.lightweightSession().use { session ->
            session.events.append(UUID.randomUUID(), AssignmentSubmitted("untagged", 1))
            val plain = WireCounter.roundTripsOf { session.saveChanges() }

            lateinit var boundary: EventBoundary<StudentCourseEnrollment>
            assertEquals(1, WireCounter.roundTripsOf { boundary = boundary(session, query) })
            boundary.appendMany(tagged(session, AssignmentSubmitted("HW1", 1), student), tagged(session, AssignmentSubmitted("HW2", 1), course))
            assertEquals(plain, WireCounter.roundTripsOf { session.saveChanges() })

            assertEquals(1, WireCounter.roundTripsOf {
                val batch = session.createBatchQuery()
                val fetched = batch.events.fetchForWritingByTags<StudentCourseEnrollment>(query)
                val events = batch.events.queryByTags(query)
                batch.execute()
                boundary = fetched.get()
                assertEquals(events.get().size, boundary.events().size)
            })
            append(StudentDropped("moved"), student)
            boundary.appendOne(tagged(session, AssignmentSubmitted("HW3", 1), student))
            // the save, its rollback, and the read that finds what moved the boundary
            assertEquals(3, WireCounter.roundTripsOf { conflictOf(session) })
        }
    }

    /** What a refused save checked is checked again: its events cannot be stored by trying once more. */
    @Test
    fun a_refused_save_tried_again_is_refused_again() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        store.lightweightSession().use { session ->
            val boundary = boundary(session, EventTagQuery().or(student))
            append(StudentEnrolled("elsewhere", "Math"), student)
            boundary.appendOne(tagged(session, AssignmentSubmitted("HW1", 1), student))

            conflictOf(session)
            conflictOf(session)

            // ...and giving the events up gives the check up with them
            session.ejectAllPendingChanges()
            val retry = boundary(session, EventTagQuery().or(student))
            retry.appendOne(tagged(session, AssignmentSubmitted("HW1", 1), student))
            session.saveChanges()
        }
        assertEquals(2, session.events.queryByTags(EventTagQuery().or(student)).size)
    }

    /** The numbers a lost save drew are filled, as those of any failed save the store learned of from its answers. */
    @Test
    fun a_lost_boundary_leaves_no_gap_in_the_sequence() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        store.lightweightSession().use { session ->
            val boundary = boundary(session, EventTagQuery().or(student))
            append(StudentEnrolled("elsewhere", "Math"), student)
            boundary.appendMany(tagged(session, AssignmentSubmitted("HW1", 1), student), tagged(session, AssignmentSubmitted("HW2", 1), student))
            conflictOf(session)
        }
        val last = append(StudentDropped("after"), student).sequence()
        store.close()

        assertEquals((1..last).toList(), rows.select("seq_id", "mt_events", "order by seq_id").map { it[0] as Long })
        assertEquals(2, rows.select("seq_id", "mt_events", "where type = 'tombstone'").size)
    }

    @Test
    fun the_command_pipeline_runs_a_lost_decision_again() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        var attempts = 0
        val seen = CommandPipeline.builder(store).build().execute(student, SessionHandler<StudentId, Int> { id, session ->
            val boundary = boundary(session, EventTagQuery().or(id))
            if (attempts++ == 0) append(StudentEnrolled("elsewhere", "Math"), id)
            boundary.appendOne(tagged(session, AssignmentSubmitted("HW1", 1), id))
            boundary.events().size
        })

        assertEquals(2, attempts)
        assertEquals(1, seen)
        assertEquals(2, session.events.queryByTags(EventTagQuery().or(student)).size)
    }

    /** The transaction is the caller's: the conflict is read in it, and it is still the caller's to end. */
    @Test
    fun a_boundary_lost_in_a_transaction_of_the_callers_names_what_moved_it() {
        enrollments()
        val student = StudentId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), student)
        lateinit var conflicting: Event<*>
        dataSource().connection.use { connection ->
            connection.autoCommit = false
            val violation = assertThrows(DcbConcurrencyException::class.java) {
                CommandPipeline.builder(store).build().execute(student, SessionHandler<StudentId, Unit> { id, session ->
                    val boundary = boundary(session, EventTagQuery().or(id))
                    conflicting = append(StudentDropped("elsewhere"), id)
                    boundary.appendOne(tagged(session, AssignmentSubmitted("HW1", 1), id))
                }, CallerOwnedTransaction(connection))
            }
            assertEquals(conflicting.sequence(), violation.conflictingSequence)
            connection.createStatement().use { it.execute("select 1") }
            connection.rollback()
        }
    }

    @Test
    fun a_boundary_that_cannot_be_fetched_is_refused_and_nothing_is_sent() {
        enrollments()
        store.storage.applyAllConfiguredChangesToDatabase()
        store.lightweightSession().use { session ->
            assertEquals(0, WireCounter.roundTripsOf {
                assertThrows(IllegalArgumentException::class.java) { boundary(session, EventTagQuery()) }
                val unregistered = assertThrows(IllegalStateException::class.java) { boundary(session, EventTagQuery().or(ProgramId(UUID.randomUUID()))) }
                assertTrue(unregistered.message!!.contains("ProgramId"), unregistered.message)
                val batch = session.createBatchQuery()
                assertThrows(IllegalArgumentException::class.java) { batch.events.fetchForWritingByTags<StudentCourseEnrollment>(EventTagQuery()) }
            })
        }
    }

    /** One stream id under two tenants is two streams, and one tag value under two tenants two boundaries. */
    @Test
    fun a_boundary_is_its_tenants_own() {
        enrollments(tenancy = TenancyStyle.CONJOINED)
        val course = CourseId(UUID.randomUUID())
        append(StudentEnrolled("Alice", "Math"), course, tenant = "red")

        open("red").use { session ->
            val boundary = boundary(session, EventTagQuery().or(course))
            append(StudentEnrolled("Other", "Math"), course, tenant = "blue")
            boundary.appendOne(tagged(session, AssignmentSubmitted("HW1", 1), course))
            session.saveChanges()
        }

        // through a tenant's session in another's unit of work, the boundary is that tenant's (a difference from Marten 10.7.0)
        store.lightweightSession().use { outer ->
            val red = outer.forTenant("red")
            val boundary = red.events.fetchForWritingByTags<StudentCourseEnrollment>(EventTagQuery().or(course))
            assertEquals(2, boundary.events().size)
            append(StudentDropped("elsewhere"), course, tenant = "red")
            boundary.appendOne(red.events.buildEvent(AssignmentSubmitted("HW2", 1)).withTag(course))
            conflictOf(outer)
        }
        assertNotEquals(0, open("red").use { it.events.queryByTags(EventTagQuery().or(course)).size })
    }

    /** Two decisions of one tenant, each through `forTenant` of a session of nobody's: Marten 10.7.0 commits both (JasperFx/marten#6484). */
    @Test
    fun two_boundaries_of_one_tenant_through_other_sessions_elect_one_winner() {
        enrollments(tenancy = TenancyStyle.CONJOINED)
        val course = CourseId(UUID.randomUUID())
        val query = EventTagQuery().or(course)

        store.lightweightSession().use { first ->
            store.lightweightSession("blue").use { second ->
                for (session in listOf(first, second)) {
                    val red = session.forTenant("red")
                    red.events.fetchForWritingByTags<StudentCourseEnrollment>(query)
                        .appendOne(red.events.buildEvent(StudentEnrolled("Alice", "Math")).withTag(course))
                }
                second.saveChanges()
                conflictOf(first)
            }
        }
        assertEquals(1, open("red").use { it.events.queryByTags(query) }.size)
    }

    /**
     * With single tenancy the version rows are the tenant's the session names, as Marten's are, so sessions that name
     * two tenants do not see one another's decisions: a gap of both runtimes (JasperFx/marten#6485).
     */
    @Test
    fun sessions_that_name_two_tenants_of_a_single_tenancy_store_both_commit() {
        enrollments()
        val course = CourseId(UUID.randomUUID())
        open("red").use { red ->
            open("blue").use { blue ->
                for (session in listOf(red, blue)) {
                    boundary(session, EventTagQuery().or(course))
                    // each to a stream of its own: through the boundary both would go to the course's, which has one tenant
                    session.events.append(UUID.randomUUID(), tagged(session, StudentEnrolled("Alice", "Math"), course))
                }
                red.saveChanges()
                blue.saveChanges()
            }
        }
        assertEquals(2, store.querySession().use { it.events.queryByTags(EventTagQuery().or(course)) }.size)
    }
}

class EventTagBoundaryTests : EventTagBoundaryTestsBase("events_tag_boundaries", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickEventTagBoundaryTests : EventTagBoundaryTestsBase("events_tag_boundaries_quick", EventAppendMode.QUICK)
