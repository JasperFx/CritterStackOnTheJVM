package net.jasperfx.marten.compliance

import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.tags.EventBoundary
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.SessionHandler
import net.jasperfx.marten.compliance.fixture.ComplianceDcbAppendFixture
import net.jasperfx.marten.compliance.fixture.ComplianceDcbAppendTagValueFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.fetchForWritingByTags
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.Aggregate
import net.jasperfx.weasel.CallerOwnedTransaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

// Workshop seating: two tag types on one workshop, so two decisions can read one tag and append under the other
data class WorkshopSeatsTag(val value: UUID)

data class WorkshopWaitlistTag(val value: UUID)

data class WorkshopSeatTaken(val memberId: UUID)

data class WorkshopWaitlistJoined(val memberId: UUID)

@Aggregate
class WorkshopSeating {
    var seatsTaken: Int = 0
    var waitlisted: Int = 0

    fun apply(@Suppress("UNUSED_PARAMETER") e: WorkshopSeatTaken) { seatsTaken++ }

    fun apply(@Suppress("UNUSED_PARAMETER") e: WorkshopWaitlistJoined) { waitlisted++ }
}

// Library loans: one tag, several event types, for the conditions that name types
data class LoanTag(val value: UUID)

data class LoanBookReturned(val daysLate: Int)

data class LoanReminderSent(val number: Int)

data class LoanExtended(val days: Int)

@Aggregate
class LoanState {
    var returned: Boolean = false
    var reminders: Int = 0

    fun apply(@Suppress("UNUSED_PARAMETER") e: LoanBookReturned) { returned = true }

    fun apply(@Suppress("UNUSED_PARAMETER") e: LoanReminderSent) { reminders++ }
}

// The dcb.events examples: a unique username, a gapless invoice number, course subscriptions
data class UsernameTag(val value: String)

data class UsernameClaimed(val username: String)

data class UsernameReleased(val username: String)

data class UsernameLookedUp(val username: String)

@Aggregate
class UsernameAvailability {
    var taken: Boolean = false

    fun apply(@Suppress("UNUSED_PARAMETER") e: UsernameClaimed) { taken = true }

    fun apply(@Suppress("UNUSED_PARAMETER") e: UsernameReleased) { taken = false }
}

data class InvoiceSeriesTag(val value: UUID)

data class InvoiceNumbered(val number: Int)

data class InvoiceSeriesViewed(val by: String)

@Aggregate
class InvoiceSeries {
    var highest: Int = 0

    fun apply(e: InvoiceNumbered) { highest = maxOf(highest, e.number) }
}

data class SubscriptionCourseTag(val value: UUID)

data class SubscriptionStudentTag(val value: UUID)

data class CourseSubscribed(val courseId: UUID, val studentId: UUID)

@Aggregate
class CourseSubscriptions {
    var subscriptions: MutableList<CourseSubscribed> = ArrayList()

    fun apply(e: CourseSubscribed) { subscriptions.add(e) }
}

/**
 * The DCB append condition (marten#5887): a boundary's save fails if, and only if, an event its query matches was
 * appended after the boundary was read. Everything else commits, concurrent saves never deadlock, and a save that
 * loses writes nothing. JasperFx.Events.ComplianceTests' `Suites/DcbAppendConditionCompliance.cs` at JasperFx 3.35.0.
 *
 * The store makes no second attempt at a write: a deadlock's victim that commits a moment later would look like a
 * save that waited for a lock. The racers run on threads of their own.
 */
abstract class DcbAppendConditionComplianceBase<F : StoreFixture>(fixtureType: Class<F>) : EventStoreComplianceSuite<F>(fixtureType) {
    /** How many claims a race for one username may end with. */
    protected open val claimsOfARace: IntRange get() = 1..1

    private fun tagged(session: DocumentSession, data: Any, vararg tags: Any): Event<*> =
        session.events.buildEvent(data).also { it.withTags(tags.asList()) }

    /** A session a racer opens and closes on its own thread. */
    private inline fun <R> inSession(body: (DocumentSession) -> R): R = store.lightweightSession().use(body)

    private fun appendElsewhere(data: Any, vararg tags: Any) = inSession { session ->
        session.events.append(UUID.randomUUID(), tagged(session, data, *tags))
        session.saveChanges()
    }

    private fun count(query: EventTagQuery): Int = inSession { it.events.queryByTags(query).size }

    private fun seatsOf(workshop: UUID) = EventTagQuery().or(WorkshopSeatsTag(workshop))

    private fun waitlistOf(workshop: UUID) = EventTagQuery().or(WorkshopWaitlistTag(workshop))

    private fun returnsOf(loan: LoanTag) = EventTagQuery().or(loan).andEventsOfType(LoanBookReturned::class.java)

    private fun remindersOf(loan: LoanTag) = EventTagQuery().or(loan).andEventsOfType(LoanReminderSent::class.java)

    private fun seedSeat(workshop: UUID) = inSession { session ->
        val boundary = session.events.fetchForWritingByTags<WorkshopSeating>(seatsOf(workshop))
        boundary.appendOne(tagged(session, WorkshopSeatTaken(UUID.randomUUID()), WorkshopSeatsTag(workshop)))
        session.saveChanges()
    }

    // ---- reading a tag is not writing it ----

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun two_boundaries_whose_appends_carry_no_tag_the_other_reads_both_commit(seeded: Boolean) {
        val workshop = UUID.randomUUID()
        if (seeded) seedSeat(workshop)

        val a = openSession()
        val b = openSession()
        val boundaryA = a.events.fetchForWritingByTags<WorkshopSeating>(seatsOf(workshop))
        val boundaryB = b.events.fetchForWritingByTags<WorkshopSeating>(seatsOf(workshop))

        boundaryA.appendOne(tagged(a, WorkshopWaitlistJoined(UUID.randomUUID()), WorkshopWaitlistTag(workshop)))
        boundaryB.appendOne(tagged(b, WorkshopWaitlistJoined(UUID.randomUUID()), WorkshopWaitlistTag(workshop)))

        a.saveChanges()
        b.saveChanges()

        assertEquals(2, count(waitlistOf(workshop)))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun an_append_matching_the_query_still_conflicts(seeded: Boolean) {
        val workshop = UUID.randomUUID()
        if (seeded) seedSeat(workshop)

        val a = openSession()
        val b = openSession()
        val boundaryA = a.events.fetchForWritingByTags<WorkshopSeating>(seatsOf(workshop))
        val boundaryB = b.events.fetchForWritingByTags<WorkshopSeating>(seatsOf(workshop))

        boundaryA.appendOne(tagged(a, WorkshopSeatTaken(UUID.randomUUID()), WorkshopSeatsTag(workshop)))
        boundaryB.appendOne(tagged(b, WorkshopWaitlistJoined(UUID.randomUUID()), WorkshopWaitlistTag(workshop)))

        a.saveChanges()
        assertThrows<DcbConcurrencyException> { b.saveChanges() }
    }

    /** The boundary's own append carries none of the tags it read, so only a check of what was read finds the conflict. */
    @Test
    fun a_plain_append_matching_the_query_conflicts_with_a_boundary_appending_elsewhere() {
        val workshop = UUID.randomUUID()

        val session = openSession()
        val boundary = session.events.fetchForWritingByTags<WorkshopSeating>(seatsOf(workshop))

        appendElsewhere(WorkshopSeatTaken(UUID.randomUUID()), WorkshopSeatsTag(workshop))

        boundary.appendOne(tagged(session, WorkshopWaitlistJoined(UUID.randomUUID()), WorkshopWaitlistTag(workshop)))
        assertThrows<DcbConcurrencyException> { session.saveChanges() }
    }

    /** marten#5887's load: many decisions over one boundary, none of which appends what the others read. All commit. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun concurrent_boundaries_whose_appends_the_others_do_not_read_all_commit(seeded: Boolean) {
        val racers = 16
        repeat(20) {
            val workshop = UUID.randomUUID()
            if (seeded) seedSeat(workshop)

            val gate = Gate(racers)
            val failures = race(racers) {
                inSession { session ->
                    val boundary = session.events.fetchForWritingByTags<WorkshopSeating>(seatsOf(workshop))
                    gate.arriveAndWait()
                    boundary.appendOne(tagged(session, WorkshopWaitlistJoined(UUID.randomUUID()), WorkshopWaitlistTag(workshop)))
                    session.saveChanges()
                }
            }

            assertEquals(emptyList<Throwable>(), failures)
            assertEquals(racers, count(waitlistOf(workshop)))
        }
    }

    /** Each append matches the other's query, so exactly one commits and the other loses with a conflict, never a deadlock. */
    @Test
    fun crossed_boundaries_lose_with_a_dcb_conflict_not_a_deadlock() {
        repeat(50) {
            val workshop = UUID.randomUUID()
            val gate = Gate(2)

            val failures = race(
                { decide<WorkshopSeating>(gate, seatsOf(workshop)) { tagged(it, WorkshopWaitlistJoined(UUID.randomUUID()), WorkshopWaitlistTag(workshop)) } },
                { decide<WorkshopSeating>(gate, waitlistOf(workshop)) { tagged(it, WorkshopSeatTaken(UUID.randomUUID()), WorkshopSeatsTag(workshop)) } },
            )

            assertEquals(1, failures.size)
            shouldAllBeConflicts(failures)
        }
    }

    private inline fun <reified T : Any> decide(gate: Gate, query: EventTagQuery, append: (DocumentSession) -> Event<*>) = inSession { session ->
        val boundary = session.events.fetchForWritingByTags<T>(query)
        gate.arriveAndWait()
        boundary.appendOne(append(session))
        session.saveChanges()
    }

    // ---- what a condition matches ----

    /** A save is not checked against its own events. */
    @Test
    fun a_boundary_appending_events_its_own_query_matches_commits_them_all() {
        val series = InvoiceSeriesTag(UUID.randomUUID())
        val query = EventTagQuery().or(series).andEventsOfType(InvoiceNumbered::class.java)

        val session = openSession()
        val boundary = session.events.fetchForWritingByTags<InvoiceSeries>(query)
        boundary.appendMany(
            tagged(session, InvoiceNumbered(1), series), tagged(session, InvoiceNumbered(2), series), tagged(session, InvoiceNumbered(3), series),
        )
        session.saveChanges()

        assertEquals(3, count(query))
    }

    @Test
    fun a_rejected_append_writes_nothing() {
        val series = InvoiceSeriesTag(UUID.randomUUID())
        val query = EventTagQuery().or(series).andEventsOfType(InvoiceNumbered::class.java)

        val loser = openSession()
        val boundary = loser.events.fetchForWritingByTags<InvoiceSeries>(query)

        val winner = openSession()
        winner.events.fetchForWritingByTags<InvoiceSeries>(query).appendOne(tagged(winner, InvoiceNumbered(1), series))
        winner.saveChanges()

        boundary.appendOne(tagged(loser, InvoiceNumbered(1), series))
        boundary.appendOne(tagged(loser, InvoiceSeriesViewed("loser"), series))
        assertThrows<DcbConcurrencyException> { loser.saveChanges() }

        assertEquals(1, count(EventTagQuery().or(series)))

        // ...and the loser's attempt left nothing behind that would fail the next honest decision
        val next = openSession()
        val retry = next.events.fetchForWritingByTags<InvoiceSeries>(query)
        assertEquals(1, shouldNotBeNull(retry.aggregate()).highest)
        retry.appendOne(tagged(next, InvoiceNumbered(2), series))
        next.saveChanges()
    }

    @Test
    fun an_event_of_a_selected_type_with_another_tag_value_does_not_conflict() {
        val mine = UsernameTag("alice-" + UUID.randomUUID())
        val other = UsernameTag("bob-" + UUID.randomUUID())

        val session = openSession()
        val boundary = session.events.fetchForWritingByTags<UsernameAvailability>(
            EventTagQuery().or(mine).andEventsOfType(UsernameClaimed::class.java, UsernameReleased::class.java),
        )

        appendElsewhere(UsernameClaimed(other.value), other)

        boundary.appendOne(tagged(session, UsernameClaimed(mine.value), mine))
        session.saveChanges()
    }

    /** marten#5887's own repro: a reminder lands on the loan of a decision that selects only returns. */
    @Test
    open fun an_event_of_a_type_the_condition_does_not_name_does_not_conflict() {
        val loan = LoanTag(UUID.randomUUID())

        val session = openSession()
        val boundary = session.events.fetchForWritingByTags<LoanState>(returnsOf(loan))

        appendElsewhere(LoanReminderSent(1), loan)

        boundary.appendOne(tagged(session, LoanBookReturned(0), loan))
        session.saveChanges()
    }

    @Test
    fun an_event_of_a_type_the_condition_names_conflicts() {
        val loan = LoanTag(UUID.randomUUID())

        val session = openSession()
        val boundary = session.events.fetchForWritingByTags<LoanState>(returnsOf(loan))

        appendElsewhere(LoanBookReturned(3), loan)

        boundary.appendOne(tagged(session, LoanBookReturned(0), loan))
        assertThrows<DcbConcurrencyException> { session.saveChanges() }
    }

    @Test
    fun a_condition_naming_no_event_type_conflicts_with_any_type() {
        val loan = LoanTag(UUID.randomUUID())

        val session = openSession()
        val boundary = session.events.fetchForWritingByTags<LoanState>(EventTagQuery().or(loan))

        appendElsewhere(LoanExtended(7), loan)

        boundary.appendOne(tagged(session, LoanBookReturned(0), loan))
        assertThrows<DcbConcurrencyException> { session.saveChanges() }
    }

    @Test
    open fun a_condition_naming_several_types_conflicts_with_each_of_them_only() {
        val loan = LoanTag(UUID.randomUUID())
        val query = EventTagQuery().or(loan).andEventsOfType(LoanBookReturned::class.java, LoanReminderSent::class.java)

        inSession { session ->
            val boundary = session.events.fetchForWritingByTags<LoanState>(query)
            appendElsewhere(LoanExtended(7), loan)
            boundary.appendOne(tagged(session, LoanReminderSent(1), loan))
            session.saveChanges()
        }

        inSession { session ->
            val boundary = session.events.fetchForWritingByTags<LoanState>(query)
            appendElsewhere(LoanReminderSent(2), loan)
            boundary.appendOne(tagged(session, LoanBookReturned(1), loan))
            assertThrows<DcbConcurrencyException> { session.saveChanges() }
        }
    }

    @Test
    fun the_boundary_reads_exactly_the_events_its_condition_selects() {
        val loan = LoanTag(UUID.randomUUID())
        appendElsewhere(LoanReminderSent(1), loan)
        appendElsewhere(LoanReminderSent(2), loan)
        appendElsewhere(LoanExtended(7), loan)

        val boundary = openSession().events.fetchForWritingByTags<LoanState>(remindersOf(loan))

        assertEquals(2, shouldNotBeNull(boundary.aggregate()).reminders)
        assertEquals(2, boundary.events().size)
    }

    /**
     * Writer A appends a matching event, with the lower sequence, and holds its transaction open. Writer B appends and
     * commits one above it. The decision reads B and not A, and then A commits: the append must fail. A check for
     * "anything matching above the highest sequence I read" misses it. C#'s `HoldAppendOpenAsync` is the command
     * pipeline in a transaction the test owns.
     */
    @Test
    fun an_event_in_flight_below_what_the_decision_read_still_conflicts() {
        val course = SubscriptionCourseTag(UUID.randomUUID())
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val query = EventTagQuery().or(course).or(student)

        store.options.dataSource.connection.use { connection ->
            connection.autoCommit = false
            CommandPipeline.builder(store).build().execute(Unit, SessionHandler<Unit, Unit> { _, held ->
                held.events.startStream(UUID.randomUUID(), tagged(held, CourseSubscribed(course.value, UUID.randomUUID()), course))
            }, CallerOwnedTransaction(connection))

            appendElsewhere(CourseSubscribed(UUID.randomUUID(), student.value), student)

            val decision = openSession()
            val boundary = decision.events.fetchForWritingByTags<CourseSubscriptions>(query)
            assertEquals(1, boundary.events().size)
            connection.commit()

            boundary.appendOne(tagged(decision, CourseSubscribed(course.value, student.value), course, student))
            assertThrows<DcbConcurrencyException> { decision.saveChanges() }
        }
    }

    // ---- several boundaries in one session (jasperfx#1472) ----

    private fun studentOf(student: SubscriptionStudentTag) = EventTagQuery().or(student)

    private fun subscribed(session: DocumentSession, student: SubscriptionStudentTag, course: SubscriptionCourseTag) =
        tagged(session, CourseSubscribed(course.value, student.value), student, course)

    private fun aCourse() = SubscriptionCourseTag(UUID.randomUUID())

    private fun boundaryOf(session: DocumentSession, query: EventTagQuery): EventBoundary<CourseSubscriptions> =
        session.events.fetchForWritingByTags<CourseSubscriptions>(query)

    private fun subscribeThroughABoundary(student: SubscriptionStudentTag) = inSession { session ->
        boundaryOf(session, studentOf(student)).appendOne(subscribed(session, student, aCourse()))
        session.saveChanges()
    }

    @Test
    fun the_same_boundary_fetched_twice_can_still_append() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val session = openSession()

        boundaryOf(session, studentOf(student))
        boundaryOf(session, studentOf(student)).appendOne(subscribed(session, student, aCourse()))

        session.saveChanges()
    }

    @Test
    fun two_boundaries_overlapping_on_one_tag_can_still_append() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val course = aCourse()
        val session = openSession()

        // Both queries name the student; only the second names the course
        boundaryOf(session, studentOf(student))
        boundaryOf(session, EventTagQuery().or(student).or(course)).appendOne(subscribed(session, student, course))

        session.saveChanges()
    }

    @Test
    fun a_twice_fetched_boundary_is_still_checked_against_a_concurrent_append() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val query = studentOf(student)

        val session1 = openSession()
        boundaryOf(session1, query)
        val boundary1 = boundaryOf(session1, query)

        subscribeThroughABoundary(student)

        boundary1.appendOne(subscribed(session1, student, aCourse()))

        assertSame(query, assertThrows<DcbConcurrencyException> { session1.saveChanges() }.query)
    }

    /** The first read is the one the caller may have reasoned from. */
    @Test
    fun the_oldest_read_of_a_boundary_is_the_one_enforced() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val query = studentOf(student)

        val session1 = openSession()
        boundaryOf(session1, query)

        // Another session moves the boundary between session1's two reads
        subscribeThroughABoundary(student)

        boundaryOf(session1, query).appendOne(subscribed(session1, student, aCourse()))

        assertThrows<DcbConcurrencyException> { session1.saveChanges() }
    }

    @Test
    fun appending_through_both_of_two_boundaries_over_one_tag() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val session = openSession()

        val first = boundaryOf(session, studentOf(student))
        val second = boundaryOf(session, studentOf(student))
        first.appendOne(subscribed(session, student, aCourse()))
        second.appendOne(subscribed(session, student, aCourse()))

        session.saveChanges()
        assertEquals(2, count(studentOf(student)))
    }

    @Test
    fun two_disjoint_boundaries_in_one_session_can_append() {
        val studentA = SubscriptionStudentTag(UUID.randomUUID())
        val studentB = SubscriptionStudentTag(UUID.randomUUID())
        val session = openSession()

        boundaryOf(session, studentOf(studentA))
        boundaryOf(session, studentOf(studentB)).appendOne(subscribed(session, studentB, aCourse()))

        session.saveChanges()
    }

    @Test
    fun a_boundary_re_fetched_after_a_committed_save_is_still_enforced() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val course = aCourse()

        val session = openSession()
        boundaryOf(session, studentOf(student)).appendOne(subscribed(session, student, course))
        session.saveChanges()

        val second = boundaryOf(session, studentOf(student))

        appendElsewhere(CourseSubscribed(course.value, student.value), student)

        second.appendOne(subscribed(session, student, course))
        assertThrows<DcbConcurrencyException> { session.saveChanges() }
    }

    @Test
    fun two_sessions_that_append_nothing_do_not_conflict() {
        val query = studentOf(SubscriptionStudentTag(UUID.randomUUID()))
        val session1 = openSession()
        val session2 = openSession()
        boundaryOf(session1, query)
        boundaryOf(session2, query)

        session2.saveChanges()
        session1.saveChanges()
    }

    @Test
    fun a_session_that_appends_nothing_does_not_invalidate_a_concurrent_append() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val query = studentOf(student)
        val session1 = openSession()
        val session2 = openSession()
        val boundary = boundaryOf(session1, query)
        boundaryOf(session2, query)
        boundary.appendOne(subscribed(session1, student, aCourse()))

        session2.saveChanges()
        session1.saveChanges()
    }

    @Test
    fun a_session_that_appends_nothing_does_not_throw_when_the_boundary_moved() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val session1 = openSession()
        boundaryOf(session1, studentOf(student))

        subscribeThroughABoundary(student)

        session1.saveChanges()
    }

    /** The retry idiom: the first read is not still pending after the save. */
    @Test
    fun a_boundary_re_fetched_after_a_no_op_save_can_append() {
        val student = SubscriptionStudentTag(UUID.randomUUID())
        val session = openSession()

        boundaryOf(session, studentOf(student))
        session.saveChanges()

        boundaryOf(session, studentOf(student)).appendOne(subscribed(session, student, aCourse()))
        session.saveChanges()
    }

    // ---- racing decisions ----

    @Test
    fun disjoint_boundaries_in_parallel_never_conflict() {
        repeat(10) {
            val failures = race(24) {
                val series = InvoiceSeriesTag(UUID.randomUUID())
                inSession { session ->
                    val boundary = session.events.fetchForWritingByTags<InvoiceSeries>(
                        EventTagQuery().or(series).andEventsOfType(InvoiceNumbered::class.java),
                    )
                    boundary.appendOne(tagged(session, InvoiceNumbered(1), series))
                    session.saveChanges()
                }
            }

            assertEquals(emptyList<Throwable>(), failures)
        }
    }

    @Test
    open fun concurrent_decisions_appending_types_the_others_do_not_select_all_commit() {
        val racers = 16
        repeat(20) {
            val loan = LoanTag(UUID.randomUUID())
            appendElsewhere(LoanBookReturned(0), loan)

            val gate = Gate(racers)
            val failures = race(racers) { decide<LoanState>(gate, returnsOf(loan)) { tagged(it, LoanReminderSent(1), loan) } }

            assertEquals(emptyList<Throwable>(), failures)
        }
    }

    @Test
    fun concurrent_decisions_appending_the_type_they_select_elect_one_winner() {
        val racers = 16
        repeat(20) {
            val loan = LoanTag(UUID.randomUUID())
            val gate = Gate(racers)
            val failures = race(racers) { decide<LoanState>(gate, returnsOf(loan)) { tagged(it, LoanBookReturned(0), loan) } }

            assertEquals(racers - 1, failures.size)
            shouldAllBeConflicts(failures)
        }
    }

    /** One selects returns and appends a reminder, the other the reverse, on one tag value. */
    @Test
    fun decisions_crossed_by_event_type_lose_with_a_dcb_conflict_not_a_deadlock() {
        repeat(50) {
            val loan = LoanTag(UUID.randomUUID())
            val gate = Gate(2)

            val failures = race(
                { decide<LoanState>(gate, returnsOf(loan)) { tagged(it, LoanReminderSent(1), loan) } },
                { decide<LoanState>(gate, remindersOf(loan)) { tagged(it, LoanBookReturned(0), loan) } },
            )

            assertEquals(1, failures.size)
            shouldAllBeConflicts(failures)
        }
    }

    /** dcb.events' "unique username", raced, with look-ups, a type nobody selects, landing on the same tag throughout. */
    @Test
    fun a_raced_username_is_claimed_exactly_once() {
        val claimants = 12
        repeat(15) {
            val username = UsernameTag("user-" + UUID.randomUUID())
            val query = EventTagQuery().or(username).andEventsOfType(UsernameClaimed::class.java, UsernameReleased::class.java)
            val gate = Gate(claimants + 1)

            val lookUpFailures = ArrayList<Throwable>()
            val lookUps: () -> Unit = {
                gate.arriveAndWait()
                try {
                    repeat(5) { appendElsewhere(UsernameLookedUp(username.value), username) }
                } catch (e: Throwable) {
                    lookUpFailures.add(e)
                }
            }
            val claim: () -> Unit = {
                inSession { session ->
                    val boundary = session.events.fetchForWritingByTags<UsernameAvailability>(query)
                    gate.arriveAndWait()
                    if (boundary.aggregate()?.taken != true) {
                        boundary.appendOne(tagged(session, UsernameClaimed(username.value), username))
                        session.saveChanges()
                    }
                }
            }

            shouldAllBeConflicts(race(lookUps, *Array(claimants) { claim }))
            assertEquals(emptyList<Throwable>(), lookUpFailures)

            val claimed = count(EventTagQuery().or(username).andEventsOfType(UsernameClaimed::class.java))
            assertTrue(claimed in claimsOfARace, "$claimed claims")
        }
    }

    /** dcb.events' "invoice number": the committed numbers are exactly 1 to N, no gap and no duplicate. */
    @Test
    fun concurrently_allocated_invoice_numbers_are_gapless_and_unique() {
        val series = InvoiceSeriesTag(UUID.randomUUID())
        val query = EventTagQuery().or(series).andEventsOfType(InvoiceNumbered::class.java)
        val allocators = 10
        val invoicesEach = 5
        val allocating = CountDownLatch(allocators)
        val noiseFailed = AtomicBoolean()

        val noise: () -> Unit = {
            try {
                while (allocating.count > 0) {
                    appendElsewhere(InvoiceSeriesViewed("auditor"), series)
                    Thread.sleep(5)
                }
            } catch (e: Throwable) {
                noiseFailed.set(true)
                throw e
            }
        }
        val allocate: () -> Unit = {
            try {
                repeat(invoicesEach) { allocateNext(series, query) }
            } finally {
                allocating.countDown()
            }
        }

        assertEquals(emptyList<Throwable>(), race(noise, *Array(allocators) { allocate }))
        assertFalse(noiseFailed.get())

        val numbers = openSession().events.queryByTags(query).map { (it.data() as InvoiceNumbered).number }.sorted()
        assertEquals((1..allocators * invoicesEach).toList(), numbers)
    }

    private fun allocateNext(series: InvoiceSeriesTag, query: EventTagQuery) {
        var attempt = 0
        while (true) {
            try {
                inSession { session ->
                    val boundary = session.events.fetchForWritingByTags<InvoiceSeries>(query)
                    boundary.appendOne(tagged(session, InvoiceNumbered((boundary.aggregate()?.highest ?: 0) + 1), series))
                    session.saveChanges()
                }
                return
            } catch (e: DcbConcurrencyException) {
                if (attempt++ >= 500) throw e
            }
        }
    }

    /** dcb.events' "course subscriptions": a course capacity and a limit per student, raced over both tags. */
    @Test
    fun raced_course_subscriptions_respect_both_limits() {
        val courseCapacity = 3
        val studentLimit = 2
        val courses = List(4) { UUID.randomUUID() }
        val students = List(8) { UUID.randomUUID() }
        val next = AtomicInteger()

        val failures = race(48) {
            val course = courses[Random.nextInt(courses.size)]
            val student = students[next.getAndIncrement() % students.size]
            val query = EventTagQuery()
                .or(SubscriptionCourseTag(course)).andEventsOfType(CourseSubscribed::class.java)
                .or(SubscriptionStudentTag(student)).andEventsOfType(CourseSubscribed::class.java)

            inSession { session ->
                val boundary = session.events.fetchForWritingByTags<CourseSubscriptions>(query)
                val subscriptions = boundary.aggregate()?.subscriptions ?: emptyList()
                if (subscriptions.count { it.courseId == course } < courseCapacity &&
                    subscriptions.count { it.studentId == student } < studentLimit &&
                    subscriptions.none { it.courseId == course && it.studentId == student }
                ) {
                    boundary.appendOne(
                        tagged(session, CourseSubscribed(course, student), SubscriptionCourseTag(course), SubscriptionStudentTag(student)),
                    )
                    session.saveChanges()
                }
            }
        }

        shouldAllBeConflicts(failures)

        val query = courses.fold(EventTagQuery()) { q, course -> q.or(SubscriptionCourseTag(course)) }
        val all = openSession().events.queryByTags(query).map { it.data() as CourseSubscribed }

        assertTrue(all.isNotEmpty())
        assertTrue(all.groupBy { it.courseId }.values.all { it.size <= courseCapacity })
        assertTrue(all.groupBy { it.studentId }.values.all { it.size <= studentLimit })
        assertEquals(all.size, all.toSet().size)
    }

    private fun shouldAllBeConflicts(failures: List<Throwable>) {
        failures.firstOrNull { it !is DcbConcurrencyException }?.let { throw AssertionError("Expected nothing but DCB conflicts", it) }
    }

    private fun race(count: Int, body: () -> Unit): List<Throwable> = race(*Array(count) { body })

    /** Run every body on a thread of its own and collect what each one threw, so no racer's failure hides another's. */
    private fun race(vararg bodies: () -> Unit): List<Throwable> =
        Executors.newVirtualThreadPerTaskExecutor().use { threads ->
            bodies.map { body -> threads.submit(Callable<Throwable?> { try { body(); null } catch (e: Throwable) { e } }) }
                .mapNotNull { it.get(120, TimeUnit.SECONDS) }
        }

    /** Lets every racer finish its read before any of them saves. */
    private class Gate(count: Int) {
        private val open = CountDownLatch(count)

        fun arriveAndWait() {
            open.countDown()
            check(open.await(30, TimeUnit.SECONDS)) { "Not every racer arrived" }
        }
    }
}

/** The suite as C# runs it, in the default conflict scope: a tag value with the event types a condition names. */
class DcbAppendConditionCompliance : DcbAppendConditionComplianceBase<ComplianceDcbAppendFixture>(ComplianceDcbAppendFixture::class.java)

/**
 * The suite a second time in the other conflict scope ([net.jasperfx.marten.events.DcbConflictScope.TAG_VALUE]), in
 * `compliance_dcb_append_tag_value`. Marten 10.7.0 keeps the scope's own rows of six of these facts in
 * `dcb_append_condition_exploration.cs`; every fact runs here but the three that say an event of a type the condition does
 * not name is no conflict, which is what this scope gives up (`EventTagBoundaryTests` has it as a conflict).
 */
class TagValueScopeAppendConditionTests :
    DcbAppendConditionComplianceBase<ComplianceDcbAppendTagValueFixture>(ComplianceDcbAppendTagValueFixture::class.java) {
    /**
     * Never two, and none when a look-up landed between every claimant's read and its save: a look-up of the name is a
     * conflict in this scope. Marten's own test says the same (`a_raced_username_is_claimed_exactly_once`).
     */
    override val claimsOfARace: IntRange get() = 0..1

    // Not tests here: overrides without @Test
    override fun an_event_of_a_type_the_condition_does_not_name_does_not_conflict() = Unit

    override fun a_condition_naming_several_types_conflicts_with_each_of_them_only() = Unit

    override fun concurrent_decisions_appending_types_the_others_do_not_select_all_commit() = Unit
}
