package net.jasperfx.marten.projections

import net.jasperfx.events.Event
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.grouping.AggregateGrouper
import net.jasperfx.events.grouping.EventGrouping
import net.jasperfx.events.grouping.FanoutMode
import net.jasperfx.events.grouping.TenancyGrouping
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.TestRows
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.Handles
import net.jasperfx.projections.MultiStreamProjection
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.projections.deleteEvent
import net.jasperfx.projections.fanOut
import net.jasperfx.projections.identities
import net.jasperfx.projections.identity
import net.jasperfx.projections.identityFromEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

// ---- Marten's TestClasses.cs (EventSourcingTests.Projections.MultiStreamProjections) ----

interface UserEvent { val userId: UUID }

data class LicenseCreated(val licenseId: UUID, val name: String)
data class LicenseFeatureToggled(val licenseId: UUID, val featureToggleName: String)
data class UserGroupCreated(val groupId: UUID, val name: String)
data class SingleUserAssignedToGroup(val groupId: UUID, override val userId: UUID) : UserEvent
data class MultipleUsersAssignedToGroup(val groupId: UUID, val userIds: List<UUID>)
data class UserRegistered(override val userId: UUID, val email: String) : UserEvent
data class UserLicenseAssigned(val userId: UUID, val licenseId: UUID)

class UserFeatureToggles {
    var id: UUID = UUID(0L, 0L)
    var licenseId: UUID = UUID(0L, 0L)
    var featureToggles: MutableList<String> = ArrayList()
}

class UserGroupsAssignment {
    var id: UUID = UUID(0L, 0L)
    var groups: MutableList<UUID> = ArrayList()
}

/** What Marten's four `UserGroupsAssignmentProjection` classes share: they differ in their grouping rules only. */
@Handles(UserRegistered::class, SingleUserAssignedToGroup::class, MultipleUsersAssignedToGroup::class)
abstract class UserGroups : MultiStreamProjection<UserGroupsAssignment, UUID>(UserGroupsAssignment::class.java, UUID::class.java) {
    override fun evolve(snapshot: UserGroupsAssignment?, id: UUID, event: EventEnvelope<*>): UserGroupsAssignment {
        val view = snapshot ?: UserGroupsAssignment()
        when (val e = event.data()) {
            is SingleUserAssignedToGroup -> view.groups.add(e.groupId)
            is MultipleUsersAssignedToGroup -> view.groups.add(e.groupId)
        }
        return view
    }
}

/** Marten's `UserGroupsAssignmentProjection`: one rule per event type. */
class UserGroupsAssignmentProjection : UserGroups() {
    init {
        identity<UserRegistered, UUID> { it.userId }
        identity<SingleUserAssignedToGroup, UUID> { it.userId }
    }
}

/** Marten's `UserGroupsAssignmentProjection2`: one rule on the interface the events share. */
class UserGroupsAssignmentProjection2 : UserGroups() {
    init {
        identity<UserEvent, UUID> { it.userId }
    }
}

/** Marten's `Samples.UserGroupsAssignmentProjection`: one event, many documents. */
class UserGroupsOneToManyProjection : UserGroups() {
    init {
        identity<UserRegistered, UUID> { it.userId }
        identitiesFromEvent(MultipleUsersAssignedToGroup::class.java) { it.data().userIds }
    }
}

/** Marten's `CustomGroupers.UserGroupsAssignmentProjection`: the grouping is a function. */
class UserGroupsCustomGroupingProjection : UserGroups() {
    init {
        customGrouping { _, events, group ->
            group.addEvents(UserRegistered::class.java, { it.userId }, events)
            group.addEventsToMany(MultipleUsersAssignedToGroup::class.java, { it.userIds }, events)
        }
    }
}

/**
 * Marten's `LicenseFeatureToggledEventGrouper`: the users of a license are found by a query. The session a grouper is
 * handed is the store's own, so it queries as any session does; Marten's LINQ query is SQL here until the query
 * model exists.
 */
class LicenseFeatureToggledEventGrouper : AggregateGrouper<UUID> {
    override fun group(session: ProjectionSession, events: List<EventEnvelope<*>>, grouping: EventGrouping<UUID>) {
        val toggled = events.filter { it.data() is LicenseFeatureToggled }
        if (toggled.isEmpty()) return
        val licenses = toggled.map { (it.data() as LicenseFeatureToggled).licenseId.toString() }.distinct().toTypedArray()
        val users = (session as QuerySession)
            .query(UserFeatureToggles::class.java, "where d.data ->> 'licenseId' = any(?)", licenses).filterNotNull()
            .groupBy({ it.licenseId }, { it.id })
        grouping.addEventsToMany(LicenseFeatureToggled::class.java, { users[it.licenseId] ?: emptyList() }, toggled)
    }
}

/** Marten's `UserFeatureTogglesProjection`. */
@Handles(UserRegistered::class, UserLicenseAssigned::class, LicenseFeatureToggled::class)
class UserFeatureTogglesProjection : MultiStreamProjection<UserFeatureToggles, UUID>() {
    init {
        identity<UserRegistered, UUID> { it.userId }
        identity<UserLicenseAssigned, UUID> { it.userId }
        customGrouping(LicenseFeatureToggledEventGrouper())
    }

    override fun evolve(snapshot: UserFeatureToggles?, id: UUID, event: EventEnvelope<*>): UserFeatureToggles {
        val view = snapshot ?: UserFeatureToggles()
        when (val e = event.data()) {
            is UserLicenseAssigned -> view.licenseId = e.licenseId
            is LicenseFeatureToggled -> view.featureToggles.add(e.featureToggleName)
        }
        return view
    }
}

// ---- Marten's custom_grouper_with_events_transformation.cs ----

data class Allocation(val day: LocalDate, val hours: Double)
data class EmployeeAllocated(val employeeId: UUID, val allocations: List<Allocation>)
data class EmployeeAllocatedInMonth(val employeeId: UUID, val month: LocalDate, val allocations: List<Allocation>)

class MonthlyAllocation {
    var id: String = ""
    var employeeId: UUID = UUID(0L, 0L)
    var month: LocalDate = LocalDate.of(1, 1, 1)
    var hours: Double = 0.0
}

/** Marten's `MonthlyAllocationProjection` and its `MonthlyAllocationGrouper`: the grouping turns one event into one per month. */
@Handles(EmployeeAllocatedInMonth::class)
class MonthlyAllocationProjection : MultiStreamProjection<MonthlyAllocation, String>() {
    init {
        customGrouping { _, events, grouping ->
            for (event in events) {
                val allocated = event.data() as? EmployeeAllocated ?: continue
                for ((month, allocations) in allocated.allocations.groupBy { it.day.withDayOfMonth(1) }) {
                    grouping.addEvents("${allocated.employeeId}|$month",
                        listOf((event as Event<*>).withData(EmployeeAllocatedInMonth(allocated.employeeId, month, allocations))))
                }
            }
        }
        transformsEvent(EmployeeAllocated::class.java)
    }

    override fun evolve(snapshot: MonthlyAllocation?, id: String, event: EventEnvelope<*>): MonthlyAllocation {
        val allocation = snapshot ?: MonthlyAllocation()
        (event.data() as? EmployeeAllocatedInMonth)?.let { e ->
            allocation.employeeId = e.employeeId
            allocation.month = e.month
            allocation.hours += e.allocations.sumOf { it.hours }
        }
        return allocation
    }
}

// ---- Marten's monthly_account_activity_projection.cs ----

data class CheckingOpened(val accountName: String)
data class DepositRecorded(val amount: BigDecimal)
data class WithdrawalRecorded(val amount: BigDecimal)
data class FeeCharged(val amount: BigDecimal, val reason: String)

/** Account activity of one calendar month, keyed `{streamId}:{yyyy-MM}`. */
class MonthlyAccountActivity {
    var id: String = ""
    var accountId: UUID = UUID(0L, 0L)
    var year: Int = 0
    var month: Int = 0
    var transactionCount: Int = 0
    var totalDeposits: BigDecimal = BigDecimal.ZERO
    var totalWithdrawals: BigDecimal = BigDecimal.ZERO
    var totalFees: BigDecimal = BigDecimal.ZERO
}

@Handles(DepositRecorded::class, WithdrawalRecorded::class, FeeCharged::class)
class MonthlyAccountActivityProjection : MultiStreamProjection<MonthlyAccountActivity, String>() {
    init {
        identityFromEvent<DepositRecorded, String>(::key)
        identityFromEvent<WithdrawalRecorded, String>(::key)
        identityFromEvent<FeeCharged, String>(::key)
    }

    override fun evolve(snapshot: MonthlyAccountActivity?, id: String, event: EventEnvelope<*>): MonthlyAccountActivity {
        val activity = snapshot ?: MonthlyAccountActivity().also {
            it.accountId = event.streamId()
            it.year = month(event).year
            it.month = month(event).monthValue
        }
        activity.transactionCount++
        when (val e = event.data()) {
            is DepositRecorded -> activity.totalDeposits += e.amount
            is WithdrawalRecorded -> activity.totalWithdrawals += e.amount
            is FeeCharged -> activity.totalFees += e.amount
        }
        return activity
    }

    private fun month(e: EventEnvelope<*>): YearMonth = YearMonth.from(e.timestamp().atOffset(ZoneOffset.UTC))
    private fun key(e: EventEnvelope<*>): String = "${e.streamId()}:${month(e)}"
}

// ---- Marten's range_events_fan_out.cs ----

data class RoomBooked(val bookingId: UUID, val roomNumber: Int, val guestId: UUID, val checkIn: LocalDate, val checkOut: LocalDate)
data class CheckedOut(val bookingId: UUID, val roomNumber: Int, val leftOn: LocalDate, val bookedCheckOut: LocalDate)

/** One room on one night. No event carries this key: each event names a range of nights. */
class RoomNight(var id: String = "", var roomNumber: Int = 0, var night: LocalDate = LocalDate.of(1, 1, 1), var bookingId: UUID? = null) {
    companion object {
        fun idFor(roomNumber: Int, night: LocalDate): String = "$roomNumber:$night"
        fun idsFor(roomNumber: Int, from: LocalDate, until: LocalDate): List<String> = from.datesUntil(until).map { idFor(roomNumber, it) }.toList()
    }
}

/** Marten's `RoomNightProjection`, without its enrichment: no inline pass calls `enrichEvents` of an aggregation, in Marten or here. */
@Handles(RoomBooked::class, CheckedOut::class)
class RoomNightProjection : MultiStreamProjection<RoomNight, String>() {
    init {
        identities<RoomBooked, String> { RoomNight.idsFor(it.roomNumber, it.checkIn, it.checkOut) }
        identities<CheckedOut, String> { RoomNight.idsFor(it.roomNumber, it.leftOn, it.bookedCheckOut) }
    }

    override fun evolve(snapshot: RoomNight?, id: String, event: EventEnvelope<*>): RoomNight? = when (val e = event.data()) {
        is RoomBooked -> (snapshot ?: id.split(':').let { RoomNight(id, it[0].toInt(), LocalDate.parse(it[1])) }).also { it.bookingId = e.bookingId }
        is CheckedOut -> snapshot?.also { if (it.bookingId == e.bookingId) it.bookingId = null }
        else -> snapshot
    }
}

// ---- Marten's date_only_projection_identity.cs ----

data class SalesDay(val value: LocalDate)
data class OrderPlacedOn(val day: SalesDay, val amount: BigDecimal)

class DailyOrderTotal {
    var id: SalesDay? = null
    var amount: BigDecimal = BigDecimal.ZERO
    var orders: Int = 0
}

@Handles(OrderPlacedOn::class)
class DailyOrderTotalProjection : MultiStreamProjection<DailyOrderTotal, SalesDay>() {
    init { identity<OrderPlacedOn, SalesDay> { it.day } }

    override fun evolve(snapshot: DailyOrderTotal?, id: SalesDay, event: EventEnvelope<*>): DailyOrderTotal =
        (snapshot ?: DailyOrderTotal()).also { it.amount += (event.data() as OrderPlacedOn).amount; it.orders++ }
}

class RawDailyOrderTotal {
    var id: LocalDate = LocalDate.of(1, 1, 1)
    var amount: BigDecimal = BigDecimal.ZERO
    var orders: Int = 0
}

@Handles(OrderPlacedOn::class)
class RawDailyOrderTotalProjection : MultiStreamProjection<RawDailyOrderTotal, LocalDate>() {
    init { identity<OrderPlacedOn, LocalDate> { it.day.value } }

    override fun evolve(snapshot: RawDailyOrderTotal?, id: LocalDate, event: EventEnvelope<*>): RawDailyOrderTotal =
        (snapshot ?: RawDailyOrderTotal()).also { it.amount += (event.data() as OrderPlacedOn).amount; it.orders++ }
}

// ---- Marten's custom_transformation_of_events.cs ----

abstract class SubscriptionEvent { abstract val subscriptionId: UUID }
class ReaderSubscribed(override val subscriptionId: UUID, val newsletterId: UUID, val readerId: UUID, val firstName: String) : SubscriptionEvent()
class NewsletterOpened(override val subscriptionId: UUID, val openedAt: Instant) : SubscriptionEvent()
class ReaderUnsubscribed(override val subscriptionId: UUID) : SubscriptionEvent()

class NewsletterSubscription {
    var id: UUID = UUID(0L, 0L)
    var newsletterId: UUID = UUID(0L, 0L)
    var readerId: UUID = UUID(0L, 0L)
    var firstName: String? = null
    var opensCount: Int = 0
}

@Handles(ReaderSubscribed::class, NewsletterOpened::class)
class NewsletterSubscriptionProjection : MultiStreamProjection<NewsletterSubscription, UUID>() {
    init {
        identity<SubscriptionEvent, UUID> { it.subscriptionId }
        deleteEvent<ReaderUnsubscribed>()
        tenancyGrouping(TenancyGrouping.ACROSS_TENANTS)
    }

    override fun evolve(snapshot: NewsletterSubscription?, id: UUID, event: EventEnvelope<*>): NewsletterSubscription {
        val view = snapshot ?: NewsletterSubscription()
        when (val e = event.data()) {
            is ReaderSubscribed -> { view.newsletterId = e.newsletterId; view.readerId = e.readerId; view.firstName = e.firstName; view.opensCount = 0 }
            is NewsletterOpened -> view.opensCount++
        }
        return view
    }
}

// ---- Marten's inline_and_async_multi_stream_projections_fold_one_save_in_the_same_order.cs ----

data class LabelA(val label: String)
data class LabelB(val label: String)
data class LabelC(val label: String)

class LabelView {
    var id: String = ""
    var labels: MutableList<String> = ArrayList()
}

@Handles(LabelA::class, LabelB::class, LabelC::class)
abstract class LabelingProjection : MultiStreamProjection<LabelView, String>(LabelView::class.java, String::class.java) {
    override fun evolve(snapshot: LabelView?, id: String, event: EventEnvelope<*>): LabelView {
        val view = snapshot ?: LabelView()
        when (val e = event.data()) {
            is LabelA -> view.labels.add(e.label)
            is LabelB -> view.labels.add(e.label)
            is LabelC -> view.labels.add(e.label)
        }
        return view
    }
}

class OneIdentityRulePerEventType : LabelingProjection() {
    init {
        identity<LabelA, String> { "all" }
        identity<LabelB, String> { "all" }
    }
}

/** The groupings of Marten's other cases: what goes into the one slice, made of the save's two events. */
class GroupedLabels(group: (List<EventEnvelope<*>>) -> List<EventEnvelope<*>>) : LabelingProjection() {
    init {
        customGrouping { _, events, grouping -> for (event in group(events)) grouping.addEvent("all", event) }
    }
}

/** Marten's `StartAndStopIteratingAwaitablesSlicedProjection`: its grouping loads a document for every event. */
class CounterStarted
class CounterIncremented
class CounterNote(var id: UUID = UUID(0L, 0L))
class CounterView(var id: UUID = UUID(0L, 0L), var count: Int = 0)

@Handles(CounterStarted::class, CounterIncremented::class)
class LoadingGrouperProjection : MultiStreamProjection<CounterView, UUID>() {
    init {
        customGrouping { session, events, group ->
            for (event in events) {
                assertNotNull(session.load(CounterNote::class.java, event.streamId()))
                group.addEvent(event.streamId(), event)
            }
        }
    }

    override fun evolve(snapshot: CounterView?, id: UUID, event: EventEnvelope<*>): CounterView =
        (snapshot ?: CounterView()).also { if (event.data() is CounterIncremented) it.count++ }
}

/** A journey whose movements are the children of one event, for the fan-out's difference from JasperFx (jasperfx#1521). */
data class Movement(val direction: String, val distance: Int)
data class Travelled(val journey: String, val movements: List<Movement>)

class JourneyLog(var id: String = "", var version: Int = 0, var directions: MutableList<String> = ArrayList())

@Handles(Movement::class)
class JourneyProjection(mode: FanoutMode) : MultiStreamProjection<JourneyLog, String>() {
    init {
        identity<Travelled, String> { it.journey }
        // before grouping, a child finds its document by a rule of its own: here, the direction names it too
        if (mode == FanoutMode.BEFORE_GROUPING) identity<Movement, String> { "movements" }
        fanOut<Travelled, Movement>(mode) { it.movements }
    }

    override fun evolve(snapshot: JourneyLog?, id: String, event: EventEnvelope<*>): JourneyLog? {
        val e = event.data() as? Movement ?: return snapshot
        return (snapshot ?: JourneyLog()).also { it.directions.add(e.direction) }
    }
}

/** Counts an account's openings and closings over many streams; the balance's version is the store's. */
data class ShelfStocked(val shelf: String, val count: Int)
data class ShelfCleared(val shelf: String)
class Shelf(var id: String = "", var version: Int = 0, var items: Int = 0)

@Handles(ShelfStocked::class)
open class ShelfProjection : MultiStreamProjection<Shelf, String>(Shelf::class.java, String::class.java) {
    init {
        identity<ShelfStocked, String> { it.shelf }
        identity<ShelfCleared, String> { it.shelf }
        deleteEvent<ShelfCleared>()
    }

    override fun evolve(snapshot: Shelf?, id: String, event: EventEnvelope<*>): Shelf =
        (snapshot ?: Shelf()).also { it.items += (event.data() as ShelfStocked).count }
}

// ---- Marten's explicit_code_for_aggregation_logic.cs ----

interface Numbered { val number: Int }
data class CustomEvent(override val number: Int, val letter: Char) : Numbered
data class CustomAggregate(val id: Int = 0, val aCount: Int = 0, val bCount: Int = 0, val cCount: Int = 0, val dCount: Int = 0)

@Handles(CustomEvent::class)
class MyCustomProjection : MultiStreamProjection<CustomAggregate, Int>() {
    init { identity<Numbered, Int> { it.number } }

    override fun evolve(snapshot: CustomAggregate?, id: Int, event: EventEnvelope<*>): CustomAggregate {
        val aggregate = snapshot ?: CustomAggregate(id)
        return when ((event.data() as CustomEvent).letter) {
            'a' -> aggregate.copy(aCount = aggregate.aCount + 1)
            'b' -> aggregate.copy(bCount = aggregate.bCount + 1)
            'c' -> aggregate.copy(cCount = aggregate.cCount + 1)
            'd' -> aggregate.copy(dCount = aggregate.dCount + 1)
            else -> aggregate
        }
    }
}

// ---- Marten's Bug_2883_ievent_not_working_as_identity_source_in_multistream_projections.cs ----

class CustomerCreated
class CustomerDeleted
data class CustomerInsightsResponse(val id: String, val date: LocalDate, val newCustomers: Int)

class CustomerInsightsProjection : MultiStreamProjection<CustomerInsightsResponse, String>() {
    init {
        identityFromEvent<CustomerCreated, String> { day(it).toString() }
        identityFromEvent<CustomerDeleted, String> { day(it).toString() }
    }

    override fun evolve(snapshot: CustomerInsightsResponse?, id: String, event: EventEnvelope<*>): CustomerInsightsResponse {
        val current = snapshot ?: CustomerInsightsResponse(id, day(event), 0)
        return current.copy(newCustomers = current.newCustomers + if (event.data() is CustomerCreated) 1 else -1)
    }

    private fun day(e: EventEnvelope<*>): LocalDate = e.timestamp().atOffset(ZoneOffset.UTC).toLocalDate()
}

// ---- Marten's codegen_issue_with_IEvent.cs ----

data class FooCreated(val id: UUID)
class FooAuditLog(var id: UUID = UUID(0L, 0L), var changes: MutableList<String> = ArrayList())

class FooProjection : MultiStreamProjection<FooAuditLog, UUID>() {
    init {
        name("FooAuditLog")
        identity<FooCreated, UUID> { it.id }
    }

    override fun evolve(snapshot: FooAuditLog?, id: UUID, event: EventEnvelope<*>): FooAuditLog =
        (snapshot ?: FooAuditLog()).also { it.changes.add("Foo was updated at ${event.timestamp()}") }
}

interface RecordLogEvent { val id: UUID }
data class RecordLogCreated(override val id: UUID) : RecordLogEvent
data class RecordLogUpdated(override val id: UUID) : RecordLogEvent
data class RecordAuditLog(val id: UUID, val changes: List<String>)

class RecordProjection : MultiStreamProjection<RecordAuditLog, UUID>() {
    init {
        name("RecordAuditLog")
        identity<RecordLogEvent, UUID> { it.id }
    }

    override fun evolve(snapshot: RecordAuditLog?, id: UUID, event: EventEnvelope<*>): RecordAuditLog? = when (event.data()) {
        is RecordLogCreated -> RecordAuditLog(id, emptyList())
        is RecordLogUpdated -> snapshot?.copy(changes = snapshot.changes + "Log was updated at ${event.timestamp()}")
        else -> snapshot
    }
}

/**
 * Multi-stream projections run by the save that appends their events (#50). Marten's own tests of these paths, each
 * named beside the test, and the JVM store's: the stored rows, a refused save, the identity map, and what is refused.
 *
 * Every projection here applies its events with an explicit `evolve`: the JVM has no conventional methods on a
 * projection class. Tests that ask Marten for a rebuild or for the asynchronous lifecycle are here in their inline
 * half.
 */
class InlineMultiStreamProjectionTests : OneOffConfigurationsContext("projections_multi_stream") {
    private val rows = TestRows(::dataSource) { schemaName }

    private fun inline(projection: MultiStreamProjection<*, *>, more: (StoreOptions.Builder) -> Unit = {}): DocumentStore = storeOptions { options ->
        options.projections { it.add(projection, ProjectionLifecycle.INLINE) }
        more(options)
    }

    private fun save(vararg events: Any) = store.lightweightSession().use { session ->
        session.events.startStream(UUID.randomUUID(), *events)
        session.saveChanges()
    }

    private fun <T : Any> loaded(type: Class<T>, id: Any): T? = store.querySession().use { it.load(type, id) }

    private fun row(table: String, id: Any): Pair<Long, String>? =
        rows.select("mt_version, data::text", table, "where id = ?", id).singleOrNull()?.let { (it[0] as Number).toLong() to it[1] as String }

    // ---- Marten: simple_multi_stream_projection, simple_multi_stream_projection_with_one_to_many, custom_slicer,
    // each `multi_stream_projections_should_work`

    private fun usersAreAssignedToGroups(assign: (UUID, List<UUID>) -> Array<Any>) {
        val regular = UUID.randomUUID()
        val admin = UUID.randomUUID()
        session.events.append(regular, UserGroupCreated(regular, "Regular Users"))
        session.events.append(admin, UserGroupCreated(admin, "Admin Users"))
        session.saveChanges()

        val (anna, john, maggie, alan) = listOf("Anna", "John", "Maggie", "Alan").map { name ->
            UUID.randomUUID().also { session.events.append(it, UserRegistered(it, name)) }
        }
        session.saveChanges()

        session.events.append(admin, *assign(admin, listOf(anna, maggie)))
        session.events.append(regular, *assign(regular, listOf(john, alan)))
        session.saveChanges()

        for ((user, group) in listOf(anna to admin, maggie to admin, john to regular, alan to regular)) {
            val assignment = session.load(UserGroupsAssignment::class.java, user)!!
            assertEquals(user, assignment.id)
            assertEquals(listOf(group), assignment.groups)
        }
    }

    @Test
    fun multi_stream_projections_should_work() {
        inline(UserGroupsAssignmentProjection())
        usersAreAssignedToGroups { group, users -> users.map { SingleUserAssignedToGroup(group, it) }.toTypedArray() }
    }

    /** `UserGroupsAssignmentProjection2`, which Marten keeps as a sample only. */
    @Test
    fun one_rule_on_the_interface_of_the_events() {
        inline(UserGroupsAssignmentProjection2())
        usersAreAssignedToGroups { group, users -> users.map { SingleUserAssignedToGroup(group, it) }.toTypedArray() }
    }

    @Test
    fun multi_stream_projections_should_work_with_one_to_many() {
        inline(UserGroupsOneToManyProjection())
        usersAreAssignedToGroups { group, users -> arrayOf(MultipleUsersAssignedToGroup(group, users)) }
    }

    @Test
    fun multi_stream_projections_should_work_with_a_custom_slicer() {
        inline(UserGroupsCustomGroupingProjection())
        usersAreAssignedToGroups { group, users -> arrayOf(MultipleUsersAssignedToGroup(group, users)) }
    }

    // Marten: custom_grouper_with_document_session.multi_stream_projections_should_work
    @Test
    fun multi_stream_projections_should_work_with_a_custom_grouper_that_queries() {
        inline(UserFeatureTogglesProjection())
        val free = UUID.randomUUID()
        val premium = UUID.randomUUID()
        session.events.append(free, LicenseCreated(free, "Free Licence"))
        session.events.append(premium, LicenseCreated(premium, "Premium Licence"))
        session.saveChanges()

        val (anna, john, maggie, alan) = listOf("Anna", "John", "Maggie", "Alan").map { name ->
            UUID.randomUUID().also { session.events.append(it, UserRegistered(it, name)) }
        }
        session.saveChanges()

        for ((user, license) in listOf(anna to premium, john to free, maggie to premium, alan to free)) {
            session.events.append(user, UserLicenseAssigned(user, license))
        }
        session.saveChanges()

        session.events.append(free, LicenseFeatureToggled(free, "Login"))
        session.events.append(premium, LicenseFeatureToggled(premium, "Login"))
        session.events.append(premium, LicenseFeatureToggled(premium, "Invite"))
        session.saveChanges()

        for ((user, license) in listOf(anna to premium, john to free, maggie to premium, alan to free)) {
            val toggles = session.load(UserFeatureToggles::class.java, user)!!
            assertEquals(user, toggles.id)
            assertEquals(license, toggles.licenseId)
            assertEquals(if (license == premium) listOf("Login", "Invite") else listOf("Login"), toggles.featureToggles)
        }
    }

    // Marten: custom_grouper_with_events_transformation.multi_stream_projections_should_work
    @Test
    fun multi_stream_projections_should_work_with_a_custom_grouper_that_transforms_events() {
        inline(MonthlyAllocationProjection())
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        fun allocated(employee: UUID, vararg hours: Double) = EmployeeAllocated(employee, listOf(
            Allocation(LocalDate.of(2021, 9, 3), hours[0]), Allocation(LocalDate.of(2021, 9, 4), hours[1]),
            Allocation(LocalDate.of(2021, 10, 3), hours[2]), Allocation(LocalDate.of(2021, 10, 4), hours[3])))
        session.events.append(first, allocated(first, 9.0, 4.0, 10.0, 7.0))
        session.events.append(second, allocated(second, 1.0, 2.0, 3.0, 8.0))
        session.saveChanges()

        for ((employee, month, hours) in listOf(
            Triple(first, 9, 13.0), Triple(first, 10, 17.0), Triple(second, 9, 3.0), Triple(second, 10, 11.0))) {
            val id = "$employee|${LocalDate.of(2021, month, 1)}"
            val allocation = session.load(MonthlyAllocation::class.java, id)!!
            assertEquals(id, allocation.id)
            assertEquals(employee, allocation.employeeId)
            assertEquals(hours, allocation.hours)
        }
    }

    // ---- Marten: monthly_account_activity_projection_tests

    private fun at(data: Any, time: Instant): Event<*> = Event.of(data).also { it.timestamp(time) }

    @Test
    fun events_across_months_produce_separate_documents() {
        inline(MonthlyAccountActivityProjection())
        val account = UUID.randomUUID()
        val january = Instant.parse("2026-01-15T10:00:00Z")
        val february = Instant.parse("2026-02-03T10:00:00Z")
        store.lightweightSession().use { session ->
            session.events.startStream(account,
                at(CheckingOpened("Checking"), january), at(DepositRecorded(BigDecimal(1000)), january),
                at(WithdrawalRecorded(BigDecimal(200)), january.plus(5, ChronoUnit.DAYS)),
                at(FeeCharged(BigDecimal(5), "Monthly fee"), january.plus(10, ChronoUnit.DAYS)))
            session.saveChanges()
            session.events.append(account,
                at(DepositRecorded(BigDecimal(2000)), february), at(DepositRecorded(BigDecimal(500)), february.plus(10, ChronoUnit.DAYS)))
            session.saveChanges()
        }

        val first = loaded(MonthlyAccountActivity::class.java, "$account:2026-01")!!
        assertEquals(account, first.accountId)
        assertEquals(listOf(2026, 1, 3), listOf(first.year, first.month, first.transactionCount))
        assertEquals(listOf(BigDecimal(1000), BigDecimal(200), BigDecimal(5)), listOf(first.totalDeposits, first.totalWithdrawals, first.totalFees))

        val second = loaded(MonthlyAccountActivity::class.java, "$account:2026-02")!!
        assertEquals(listOf(2026, 2, 2), listOf(second.year, second.month, second.transactionCount))
        assertEquals(listOf(BigDecimal(2500), BigDecimal.ZERO), listOf(second.totalDeposits, second.totalWithdrawals))
    }

    @Test
    fun multiple_accounts_same_month_are_separate() {
        inline(MonthlyAccountActivityProjection())
        val one = UUID.randomUUID()
        val two = UUID.randomUUID()
        val january = Instant.parse("2026-01-10T10:00:00Z")
        store.lightweightSession().use { session ->
            session.events.startStream(one, CheckingOpened("Checking"), at(DepositRecorded(BigDecimal(500)), january))
            session.events.startStream(two, CheckingOpened("Savings"), at(DepositRecorded(BigDecimal(1000)), january))
            session.saveChanges()
        }
        assertEquals(BigDecimal(500), loaded(MonthlyAccountActivity::class.java, "$one:2026-01")!!.totalDeposits)
        assertEquals(BigDecimal(1000), loaded(MonthlyAccountActivity::class.java, "$two:2026-01")!!.totalDeposits)
    }

    // Marten: range_events_fan_out.nights_created_earlier_in_the_same_batch_are_folded_with_the_rest (the Inline row)
    @Test
    fun nights_created_earlier_in_the_same_batch_are_folded_with_the_rest() {
        inline(RoomNightProjection())
        val monday = LocalDate.of(2027, 3, 1)
        val booking = UUID.randomUUID()
        save(RoomBooked(booking, 202, UUID.randomUUID(), monday, monday.plusDays(4)), CheckedOut(booking, 202, monday.plusDays(2), monday.plusDays(4)))

        val nights = (0L..4L).map { loaded(RoomNight::class.java, RoomNight.idFor(202, monday.plusDays(it))) }
        assertNull(nights[4], "four nights and no more")
        assertEquals(listOf(booking, booking, null, null), nights.take(4).map { it!!.bookingId })
    }

    // ---- Marten: explicit_code_for_aggregation_logic (`use_inline_asynchronous` is the same test on the JVM, which
    // has one way to save)

    @Test
    fun use_inline_synchronous() {
        inline(MyCustomProjection())
        for ((number, letter) in listOf(1 to 'a', 1 to 'a', 1 to 'b', 1 to 'c', 1 to 'd', 2 to 'a', 2 to 'a', 3 to 'b', 3 to 'd', 1 to 'a', 1 to 'a')) {
            session.events.append(UUID.randomUUID(), CustomEvent(number, letter))
        }
        session.saveChanges()
        assertEquals(CustomAggregate(1, 4, 1, 1, 1), session.load(CustomAggregate::class.java, 1))
        assertEquals(CustomAggregate(2, 2, 0, 0, 0), session.load(CustomAggregate::class.java, 2))
        assertEquals(CustomAggregate(3, 0, 1, 0, 1), session.load(CustomAggregate::class.java, 3))
    }

    // ---- Marten: Bug_2883

    @Test
    fun CanUseIEventAsSourceForIdentity() {
        inline(CustomerInsightsProjection())
        val today = LocalDate.now(ZoneOffset.UTC)
        fun insights(): CustomerInsightsResponse? = listOf(today, today.plusDays(1)).firstNotNullOfOrNull { loaded(CustomerInsightsResponse::class.java, it.toString()) }
        // the day may change between the two saves, and then the second counts on a document of its own
        store.lightweightSession().use { session ->
            repeat(10) { session.events.startStream(UUID.randomUUID(), CustomerCreated()) }
            session.saveChanges()
        }
        assertEquals(1L, rows.count("mt_doc_customerinsightsresponse"))
        assertEquals(10, insights()!!.newCustomers)
        store.lightweightSession().use { session ->
            repeat(5) { session.events.startStream(UUID.randomUUID(), CustomerDeleted()) }
            session.saveChanges()
        }
        val stored = rows.select("data ->> 'newCustomers'", "mt_doc_customerinsightsresponse").sumOf { (it[0] as String).toInt() }
        assertEquals(5, stored)
    }

    // ---- Marten: codegen_issue_with_IEvent

    @Test
    fun TestAggregation() {
        inline(FooProjection())
        val id = UUID.randomUUID()
        session.events.append(UUID.randomUUID(), FooCreated(id))
        session.saveChanges()
        assertEquals(1, session.load(FooAuditLog::class.java, id)!!.changes.size)
    }

    @Test
    fun TestRecordAggregation() {
        inline(RecordProjection())
        val id = UUID.randomUUID()
        session.events.append(id, RecordLogCreated(id))
        session.events.append(id, RecordLogUpdated(id))
        session.saveChanges()
        assertEquals(1, session.load(RecordAuditLog::class.java, id)!!.changes.size)
    }

    // ---- Marten: date_only_projection_identity (the Inline rows)

    @Test
    fun one_document_per_day() {
        inline(DailyOrderTotalProjection())
        val monday = SalesDay(LocalDate.of(2026, 12, 21))
        val tuesday = SalesDay(monday.value.plusDays(1))
        store.lightweightSession().use { session ->
            session.events.startStream(UUID.randomUUID(), OrderPlacedOn(monday, BigDecimal("10")), OrderPlacedOn(tuesday, BigDecimal("5")))
            session.events.startStream(UUID.randomUUID(), OrderPlacedOn(monday, BigDecimal("2.5")))
            session.saveChanges()
        }
        val total = loaded(DailyOrderTotal::class.java, monday)!!
        assertEquals(BigDecimal("12.5"), total.amount)
        assertEquals(2, total.orders)
        assertEquals(monday, total.id)
        assertEquals(1, loaded(DailyOrderTotal::class.java, tuesday)!!.orders)
        assertEquals("date", rows.columnType("mt_doc_dailyordertotal", "id"))
    }

    @Test
    fun one_document_per_raw_day() {
        inline(RawDailyOrderTotalProjection())
        val monday = LocalDate.of(2026, 12, 21)
        store.lightweightSession().use { session ->
            session.events.startStream(UUID.randomUUID(),
                OrderPlacedOn(SalesDay(monday), BigDecimal("10")), OrderPlacedOn(SalesDay(monday.plusDays(1)), BigDecimal("5")))
            session.events.startStream(UUID.randomUUID(), OrderPlacedOn(SalesDay(monday), BigDecimal("2.5")))
            session.saveChanges()
        }
        val total = loaded(RawDailyOrderTotal::class.java, monday)!!
        assertEquals(BigDecimal("12.5"), total.amount)
        assertEquals(2, total.orders)
        assertEquals(1, loaded(RawDailyOrderTotal::class.java, monday.plusDays(1))!!.orders)
    }

    // Marten: project_events_from_multiple_streams_into_view.updateonly_event_for_custom_view_projection_should_not_create_new_document
    @Test
    fun updateonly_event_for_custom_view_projection_should_not_create_new_document() {
        storeOptions { options ->
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
            options.document(NewsletterSubscription::class.java) { it.multiTenanted() }
            options.projections { it.add(NewsletterSubscriptionProjection(), ProjectionLifecycle.INLINE) }
        }
        val subscription = UUID.randomUUID()
        session.events.startStream(NewsletterSubscription::class.java, UUID.randomUUID(),
            ReaderSubscribed(subscription, UUID.randomUUID(), UUID.randomUUID(), "John Doe"))
        session.saveChanges()
        assertNotNull(session.load(NewsletterSubscription::class.java, subscription))

        session.events.append(subscription, NewsletterOpened(subscription, Instant.now()))
        session.saveChanges()
        assertEquals(1, session.load(NewsletterSubscription::class.java, subscription)!!.opensCount)

        session.events.append(subscription, ReaderUnsubscribed(subscription))
        session.saveChanges()
        assertNull(session.load(NewsletterSubscription::class.java, subscription))
    }

    // ---- Marten: inline_and_async_multi_stream_projections_fold_one_save_in_the_same_order, the inline half. Under
    // the quick append the events have no sequence when they are folded. The two cases that copy a sequence by hand
    // are Marten's Rich append only, which the JVM does not have

    private fun foldedLabels(mode: EventAppendMode, projection: LabelingProjection, vararg events: Any): List<String> {
        inline(projection) { options -> options.events { it.appendMode(mode) } }
        session.events.startStream(UUID.randomUUID(), *events)
        session.saveChanges()
        return loaded(LabelView::class.java, "all")!!.labels
    }

    @ParameterizedTest
    @EnumSource(EventAppendMode::class, names = ["QUICK", "QUICK_WITH_SERVER_TIMESTAMPS"])
    fun the_events_of_one_save(mode: EventAppendMode) {
        assertEquals(listOf("a1", "b1", "a2", "b2", "a3"),
            foldedLabels(mode, OneIdentityRulePerEventType(), LabelA("a1"), LabelB("b1"), LabelA("a2"), LabelB("b2"), LabelA("a3")))
    }

    @ParameterizedTest
    @EnumSource(EventAppendMode::class, names = ["QUICK", "QUICK_WITH_SERVER_TIMESTAMPS"])
    fun a_new_event_added_before_the_save(mode: EventAppendMode) {
        val grouped = GroupedLabels { events -> listOf(Event.of(LabelC("c")), events[0], events[1]) }
        assertEquals(listOf("c", "a", "b"), foldedLabels(mode, grouped, LabelA("a"), LabelB("b")))
    }

    @ParameterizedTest
    @EnumSource(EventAppendMode::class, names = ["QUICK", "QUICK_WITH_SERVER_TIMESTAMPS"])
    fun a_new_event_added_after_the_save(mode: EventAppendMode) {
        val grouped = GroupedLabels { events -> listOf(events[0], events[1], Event.of(LabelC("c"))) }
        assertEquals(listOf("c", "a", "b"), foldedLabels(mode, grouped, LabelA("a"), LabelB("b")))
    }

    @ParameterizedTest
    @EnumSource(EventAppendMode::class, names = ["QUICK", "QUICK_WITH_SERVER_TIMESTAMPS"])
    fun an_event_made_with_WithData(mode: EventAppendMode) {
        val grouped = GroupedLabels { events -> listOf(events[0], (events[0] as Event<*>).withData(LabelC("c")), events[1]) }
        assertEquals(listOf("a", "c", "b"), foldedLabels(mode, grouped, LabelA("a"), LabelB("b")))
    }

    // Marten: Bug_3661_await_custom_projection_slicing.fetching_multiple_items_from_slicers_in_async_custom_projection,
    // which registers it asynchronously
    @Test
    fun fetching_multiple_items_from_slicers_in_async_custom_projection() {
        inline(LoadingGrouperProjection())
        val streams = listOf(UUID.randomUUID(), UUID.randomUUID())
        for (stream in streams) session.store(CounterNote(stream))
        session.saveChanges()
        for (stream in streams) session.events.startStream(stream, CounterStarted(), CounterIncremented(), CounterIncremented())
        session.saveChanges()
        for (stream in streams) assertEquals(2, session.load(CounterView::class.java, stream)!!.count)
    }

    // ---- the fan-out's difference from JasperFx 3.38.1

    /**
     * JasperFx/jasperfx#1521: every child of a fanned-out event is applied. JasperFx 3.38.1 starts `ApplyFanOutRules`
     * with `Distinct()` over events that are equal by data type and id, and every child has its parent's id, so
     * after a fan-out before grouping the three movements of one journey become the first of them. The owner
     * decided to keep every child (2026-12-26). It is in one place, `EventSlice.applyFanOutRules` (a slice holds an
     * event once by being the same object), and this test and `FanOutTests` in `jasperfx` hold it.
     */
    @ParameterizedTest
    @EnumSource(FanoutMode::class)
    fun a_fan_out_keeps_every_child_where_JasperFx_can_lose_some(mode: FanoutMode) {
        inline(JourneyProjection(mode))
        save(Travelled("to-the-shire", listOf(Movement("N", 1), Movement("E", 2), Movement("S", 3))))

        val id = if (mode == FanoutMode.BEFORE_GROUPING) "movements" else "to-the-shire"
        assertEquals(listOf("N", "E", "S"), loaded(JourneyLog::class.java, id)!!.directions)
    }

    // ---- the stored document

    @Test
    fun a_projected_document_is_an_application_document_with_a_revision_of_its_own() {
        inline(ShelfProjection())
        save(ShelfStocked("a", 2), ShelfStocked("a", 3))
        val (version, json) = row("mt_doc_shelf", "a")!!
        assertEquals(1L, version, "one write, whatever the number of events")
        assertEquals("""{"id": "a", "items": 5, "version": 0}""", json, "the version member holds 0, as Marten's does")

        save(ShelfStocked("a", 1))
        assertEquals(2L, row("mt_doc_shelf", "a")!!.first)
        assertEquals(6, loaded(Shelf::class.java, "a")!!.items)

        // the application can store it like any other
        store.lightweightSession().use { it.store(Shelf(id = "a", items = 10)); it.saveChanges() }
        save(ShelfStocked("a", 1))
        assertEquals(11, loaded(Shelf::class.java, "a")!!.items)
        assertEquals(4L, row("mt_doc_shelf", "a")!!.first)
    }

    @Test
    fun a_delete_event_removes_the_document_and_a_later_event_starts_another() {
        inline(ShelfProjection())
        save(ShelfStocked("a", 2))
        save(ShelfStocked("b", 2), ShelfCleared("a"))
        assertNull(row("mt_doc_shelf", "a"))
        assertNotNull(row("mt_doc_shelf", "b"))

        // a delete event decides for its whole slice, wherever it stands in it, as in JasperFx
        save(ShelfCleared("b"), ShelfStocked("b", 9))
        assertNull(row("mt_doc_shelf", "b"))

        save(ShelfCleared("never"))
        assertNull(row("mt_doc_shelf", "never"))

        save(ShelfStocked("a", 7))
        assertEquals(1L, row("mt_doc_shelf", "a")!!.first)
    }

    @Test
    fun an_event_projection_or_a_multi_stream_one_that_takes_nothing_of_a_save_writes_nothing() {
        inline(ShelfProjection())
        save(LabelA("unrelated"))
        assertEquals(0L, rows.count("mt_doc_shelf"))
    }

    // ---- the unit of work

    @Test
    fun the_projected_document_commits_with_its_events_or_not_at_all() {
        inline(ShelfProjection())
        val taken = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(taken, ShelfStocked("other", 1)); it.saveChanges() }

        store.lightweightSession().use { session ->
            session.events.startStream(UUID.randomUUID(), ShelfStocked("a", 2))
            session.events.startStream(taken, ShelfStocked("a", 100))
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
            assertNull(row("mt_doc_shelf", "a"))
            assertTrue(session.pendingChanges.operations().isEmpty(), "what the projection queued is built anew at the next save")
            assertEquals(2, session.pendingChanges.streams().size)
        }
    }

    @Test
    fun a_save_that_is_tried_again_projects_its_events_once() {
        inline(ShelfProjection())
        save(ShelfStocked("a", 1))
        val note = UUID.randomUUID()
        store.lightweightSession().use { it.store(CounterNote(note)); it.saveChanges() }

        for (tracked in listOf(false, true)) {
            val before = loaded(Shelf::class.java, "a")!!.items
            (if (tracked) store.identitySession() else store.lightweightSession()).use { session ->
                if (tracked) session.load(Shelf::class.java, "a")
                session.events.startStream(UUID.randomUUID(), ShelfStocked("a", 5))
                // a statement of the application's own that fails once: the switch is a row another connection removes
                session.queueSqlCommand("select 1 / (1 - count(*)::int) from ${table("mt_doc_counternote")} where id = ?", note) // sql-gate: the test's own schema and table, quoted
                assertThrows(RuntimeException::class.java) { session.saveChanges() }
                assertEquals(before, loaded(Shelf::class.java, "a")!!.items)

                store.lightweightSession().use { it.delete(CounterNote::class.java, note); it.saveChanges() }
                session.saveChanges()
                assertEquals(before + 5, loaded(Shelf::class.java, "a")!!.items, "applied once, tracked=$tracked")
                store.lightweightSession().use { it.store(CounterNote(note)); it.saveChanges() }
            }
        }
    }

    private fun table(name: String): String = rows.table(name).sql

    @Test
    fun an_identity_session_hands_out_the_document_its_save_projected() {
        inline(ShelfProjection())
        store.identitySession().use { session ->
            session.events.startStream(UUID.randomUUID(), ShelfStocked("a", 2))
            session.saveChanges()
            assertEquals(2, session.load(Shelf::class.java, "a")!!.items)
            session.events.startStream(UUID.randomUUID(), ShelfStocked("a", 3))
            session.saveChanges()
            assertEquals(5, session.load(Shelf::class.java, "a")!!.items)
        }
        assertEquals(5, loaded(Shelf::class.java, "a")!!.items)
    }

    @Test
    fun the_events_of_a_fetch_for_writing_are_projected() {
        inline(ShelfProjection())
        val stream = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(stream, ShelfStocked("a", 2))
            session.saveChanges()
            session.events.appendExpectingVersion(stream, 2, ShelfStocked("a", 3))
            session.saveChanges()
        }
        assertEquals(5, loaded(Shelf::class.java, "a")!!.items)
    }

    @Test
    fun a_projection_cannot_append_events() {
        class Appending : ShelfProjection() {
            override fun raiseSideEffects(operations: net.jasperfx.events.StorageOperations, slice: net.jasperfx.events.AggregateEventSlice<Shelf>) {
                (operations as net.jasperfx.marten.DocumentOperations).events.startStream(UUID.randomUUID(), LabelA("from a projection"))
            }
        }
        inline(Appending())
        val e = assertThrows(IllegalStateException::class.java) { save(ShelfStocked("a", 2)) }
        assertTrue(e.message!!.contains("projection"), e.message)
        assertEquals(0L, rows.count("mt_events"))
    }

    @Test
    fun two_projections_of_a_save_run_in_the_order_they_were_registered_and_share_the_unit_of_work() {
        storeOptions { options ->
            options.projections {
                it.add(ShelfProjection(), ProjectionLifecycle.INLINE)
                it.add(OneIdentityRulePerEventType(), ProjectionLifecycle.INLINE)
            }
        }
        save(ShelfStocked("a", 1), LabelA("one"), LabelB("two"))
        assertEquals(1, loaded(Shelf::class.java, "a")!!.items)
        assertEquals(listOf("one", "two"), loaded(LabelView::class.java, "all")!!.labels)
    }
}
