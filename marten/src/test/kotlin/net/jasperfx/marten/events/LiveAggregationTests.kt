package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventNamingStyle
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal
import java.time.Instant
import java.util.EnumMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

// ---- Marten: aggregate_stream_returns_null_if_the_aggregate_is_null_at_that_point_in_stream ----

class Start
class End
class Restart
class Increment

class HardDeletedStartAndStopAggregate {
    var count: Int = 0
    var id: UUID = UUID(0L, 0L)

    fun increment() { count++ }
}

/**
 * Marten's `HardDeletedStartAndStopProjection`. C#'s overrides `DetermineAction` over the whole list of events;
 * the JVM's projections have `evolve` alone, one event at a time, with the same arms: null is "deleted as of this
 * event", and a `Restart` of a deleted aggregate starts it again.
 */
class HardDeletedStartAndStopProjection : SingleStreamProjection<HardDeletedStartAndStopAggregate, UUID, Any>() {
    override fun evolve(snapshot: HardDeletedStartAndStopAggregate?, id: UUID, event: EventEnvelope<out Any>): HardDeletedStartAndStopAggregate? =
        when (event.data()) {
            // Have to assign the identity ourselves
            is Start -> HardDeletedStartAndStopAggregate().also { it.id = id }
            // Use explicit code to only apply this event if the snapshot already exists
            is Increment -> snapshot?.also { it.increment() }
            is End -> null
            is Restart -> snapshot ?: HardDeletedStartAndStopAggregate().also { it.id = id }
            else -> snapshot
        }
}

class HardDeletedStartAndStopAggregate2 {
    var count: Int = 0
    var id: String = ""

    fun increment() { count++ }
}

class HardDeletedStartAndStopProjection2 : SingleStreamProjection<HardDeletedStartAndStopAggregate2, String, Any>() {
    override fun evolve(snapshot: HardDeletedStartAndStopAggregate2?, id: String, event: EventEnvelope<out Any>): HardDeletedStartAndStopAggregate2? =
        when (event.data()) {
            is Start -> HardDeletedStartAndStopAggregate2().also { it.id = id }
            is Increment -> snapshot?.also { it.increment() }
            is End -> null
            is Restart -> snapshot ?: HardDeletedStartAndStopAggregate2().also { it.id = id }
            else -> snapshot
        }
}

// ---- Marten: when_finding_the_last_good_aggregation ----

class DeleteYourself

/** Marten's `SimpleMaybeDeletedAggregate`: `IRevisioned` there, a `version` member here. */
data class SimpleMaybeDeletedAggregate(
    var version: Int = 0,
    var id: UUID = UUID(0L, 0L),
    var aCount: Int = 0,
    var bCount: Int = 0,
    var cCount: Int = 0,
    var dCount: Int = 0,
    var eCount: Int = 0,
) {
    @Suppress("UNUSED_PARAMETER") fun shouldDelete(e: DeleteYourself): Boolean = true
    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { aCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent) { bCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: CEvent) { cCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: DEvent) { dCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: EEvent) { eCount++ }
}

data class SimpleAsStringMaybeDeletedAggregate(
    var version: Int = 0,
    var id: String = "",
    var aCount: Int = 0,
    var bCount: Int = 0,
    var cCount: Int = 0,
    var dCount: Int = 0,
    var eCount: Int = 0,
) {
    @Suppress("UNUSED_PARAMETER") fun shouldDelete(e: DeleteYourself): Boolean = true
    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { aCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent) { bCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: CEvent) { cCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: DEvent) { dCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: EEvent) { eCount++ }
}

/** Marten's `CountingMaybeDeletedAggregate`: it counts how often an `AEvent` was applied, across every instance. */
class CountingMaybeDeletedAggregate {
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
    var bCount: Int = 0

    @Suppress("UNUSED_PARAMETER") fun shouldDelete(e: DeleteYourself): Boolean = true

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: AEvent) {
        appliedA.incrementAndGet()
        aCount++
    }

    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent) { bCount++ }

    companion object {
        val appliedA = AtomicInteger()
    }
}

// ---- Marten: time_travelling_samples ----

enum class RoomType { Single, Double, King }

class HotelRoomsDefined(var hotelId: UUID = UUID(0L, 0L), var roomTypeCounts: Map<RoomType, Int> = emptyMap())
class RoomBooked(var hotelId: UUID = UUID(0L, 0L), var roomType: RoomType = RoomType.Single)
class GuestCheckedOut(var hotelId: UUID = UUID(0L, 0L), var guestId: UUID = UUID(0L, 0L), var roomType: RoomType = RoomType.Single)

class RoomsAvailability {
    var id: UUID = UUID(0L, 0L)
        private set
    private var roomTypeCounts: MutableMap<RoomType, Int> = EnumMap(RoomType::class.java)

    val availableSingleRooms: Int get() = roomTypeCounts.getValue(RoomType.Single)
    val availableDoubleRooms: Int get() = roomTypeCounts.getValue(RoomType.Double)
    val availableKingRooms: Int get() = roomTypeCounts.getValue(RoomType.King)

    fun apply(event: HotelRoomsDefined) {
        id = event.hotelId
        roomTypeCounts = EnumMap(event.roomTypeCounts)
    }

    fun apply(event: RoomBooked) { roomTypeCounts.merge(event.roomType, -1, Int::plus) }

    fun apply(event: GuestCheckedOut) { roomTypeCounts.merge(event.roomType, 1, Int::plus) }
}

// ---- Marten: aggregate_stream_into_samples ----

class AccountingMonthOpened(var financialAccountId: UUID = UUID(0L, 0L), var month: Int = 0, var year: Int = 0, var startingBalance: BigDecimal = BigDecimal.ZERO)
class InflowRecorded(var financialAccountId: UUID = UUID(0L, 0L), var transactionAmount: BigDecimal = BigDecimal.ZERO)
class CashWithdrawnFromATM(var financialAccountId: UUID = UUID(0L, 0L), var cashAmount: BigDecimal = BigDecimal.ZERO)
class AccountingMonthClosed(var financialAccountId: UUID = UUID(0L, 0L), var month: Int = 0, var year: Int = 0, var finalBalance: BigDecimal = BigDecimal.ZERO)

/** Marten's `FinancialAccount`. Its members have private setters there, written through Newtonsoft; plain members here. */
class FinancialAccount {
    var id: UUID = UUID(0L, 0L)
    var currentMonth: Int = 0
    var currentYear: Int = 0
    var isOpened: Boolean = false
    var balance: BigDecimal = BigDecimal.ZERO
    var version: Int = 0

    fun apply(event: AccountingMonthOpened) {
        id = event.financialAccountId
        currentMonth = event.month
        currentYear = event.year
        balance = event.startingBalance
        isOpened = true
        version++
    }

    fun apply(event: InflowRecorded) {
        balance = balance.add(event.transactionAmount)
        version++
    }

    fun apply(event: CashWithdrawnFromATM) {
        balance = balance.subtract(event.cashAmount)
        version++
    }

    @Suppress("UNUSED_PARAMETER")
    fun apply(event: AccountingMonthClosed) {
        isOpened = false
        version++
    }
}

/** Marten's `CashRegisterRepository`: the snapshot it stored, with the events after it applied on top. */
class CashRegisterRepository(private val session: net.jasperfx.marten.DocumentSession) {
    fun store(financialAccount: FinancialAccount, event: Any) {
        if (event is AccountingMonthOpened) session.store(financialAccount)
        session.events.append(financialAccount.id, event)
        session.saveChanges()
    }

    fun get(cashRegisterId: UUID): FinancialAccount? {
        val cashRegister = session.load(FinancialAccount::class.java, cashRegisterId)
        // incrementing version to not apply the same event twice
        val fromVersion = if (cashRegister != null) cashRegister.version + 1L else 0L
        return session.events.aggregateStream(cashRegisterId, state = cashRegister, fromVersion = fromVersion)
    }
}

// ---- Marten: live_aggregation_without_an_aggregate_identifier ----

/**
 * An aggregate with no id member at all: nothing is written to it but what its events say. The KSP processor takes
 * a class for an aggregate by its id member, so one with none says so with `@Aggregate`.
 */
@Aggregate
class CountOfLetters {
    var aCount: Int = 0
    var bCount: Int = 0
    var cCount: Int = 0
    var dCount: Int = 0
    var eCount: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { aCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent) { bCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: CEvent) { cCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: DEvent) { dCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: EEvent) { eCount++ }
}

// ---- Marten: Bug_4178_nested_versioned_events_dispatch_to_wrong_projection_apply_overload ----

class VersionedCustomer {
    var id: UUID = UUID(0L, 0L)
    var name: String = ""
    var email: String = ""
    var v1ApplyCallCount: Int = 0
    var v2ApplyCallCount: Int = 0

    @JvmName("applyV1")
    fun apply(e: EventEnvelope<VersionedCustomerEvents.V1.CustomerCreated>) {
        id = e.data().id
        name = e.data().name
        v1ApplyCallCount++
    }

    @JvmName("applyV2")
    fun apply(e: EventEnvelope<VersionedCustomerEvents.V2.CustomerCreated>) {
        id = e.data().id
        name = e.data().name
        email = e.data().email
        v2ApplyCallCount++
    }
}

// ---- Marten: schema_object_management ----

/** Marten's `MyAggregateProjection`, registered live: an explicit `evolve` here. */
class LiveOnlyAggregate {
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
}

class LiveOnlyAggregateProjection : SingleStreamProjection<LiveOnlyAggregate, UUID, Any>() {
    override fun evolve(snapshot: LiveOnlyAggregate?, id: UUID, event: EventEnvelope<out Any>): LiveOnlyAggregate? {
        val aggregate = snapshot ?: LiveOnlyAggregate()
        if (event.data() is AEvent) aggregate.aCount++
        return aggregate
    }
}

/** An aggregate whose id is read-only and whose `version` is a `long`. */
class LongVersioned(val id: UUID? = null) {
    var version: Long = 0
    var letters: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { letters++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent) { letters++ }
}

/**
 * Live aggregation within bounds and to the last known aggregate (#46), in the schema `events_live_aggregation`:
 * `aggregateStream` up to a version, up to a time, onto a starting state from a version, and
 * `aggregateStreamToLastKnown`. Marten 10.7.0's tests by name, each under the file it is from, and the JVM's own for
 * what the source says and no Marten test holds.
 *
 * - `EventSourcingTests/Aggregation/aggregate_stream_returns_null_if_the_aggregate_is_null_at_that_point_in_stream.cs`
 * - `EventSourcingTests/Aggregation/when_finding_the_last_good_aggregation.cs`
 * - `EventSourcingTests/Aggregation/when_doing_live_aggregations.cs`: the two facts on a version past the end of
 *   the stream. Its facts on a projection class with conventional methods are the conventions' and the session's.
 * - `EventSourcingTests/Aggregation/time_travelling_samples.cs`
 * - `EventSourcingTests/Aggregation/aggregate_stream_into_samples.cs`
 * - `EventSourcingTests/Aggregation/live_aggregation_without_an_aggregate_identifier.cs`
 * - `EventSourcingTests/Bugs/EventTypes/Bug_4178_nested_versioned_events_dispatch_to_wrong_projection_apply_overload.cs`:
 *   the facts that aggregate.
 * - `EventSourcingTests/schema_object_management.cs`: `should_not_create_tables_for_live_aggregations_when_registered_directly`.
 *
 * Marten runs these on its default append mode alone. Here each runs under the default mode and under `Quick`.
 */
abstract class LiveAggregationTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private fun tablesNamed(name: String): Long = dataSource().connection.use { connection ->
        connection.prepareStatement("select count(*) from information_schema.tables where table_schema = ? and table_name = ?").use {
            it.setString(1, schemaName)
            it.setString(2, name)
            it.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    private fun stringStore(configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        configure(options)
    }

    // =========== Marten: Aggregation/aggregate_stream_returns_null_if_the_aggregate_is_null_at_that_point_in_stream.cs

    @Test
    fun return_null_when_the_stream_does_not_exist_as_guid_identity() {
        storeOptions { it.projections { p -> p.add(HardDeletedStartAndStopProjection(), ProjectionLifecycle.LIVE) } }

        assertNull(session.events.aggregateStream<HardDeletedStartAndStopAggregate>(UUID.randomUUID()))
    }

    @Test
    fun return_correct_data_at_version_as_guid_identity() {
        storeOptions { it.projections { p -> p.add(HardDeletedStartAndStopProjection(), ProjectionLifecycle.LIVE) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(HardDeletedStartAndStopAggregate::class.java, streamId,
            Start(), Increment(), Increment(), End(), Restart(), Increment())
        session.saveChanges()

        fun at(version: Long): HardDeletedStartAndStopAggregate? = session.events.aggregateStream(streamId, version)

        // Final state
        assertEquals(1, session.events.aggregateStream<HardDeletedStartAndStopAggregate>(streamId)!!.count)
        // Version 1
        assertEquals(0, at(1)!!.count)
        // Version 2 & 3
        assertEquals(1, at(2)!!.count)
        assertEquals(2, at(3)!!.count)
        // Version 4 should be null!
        assertNull(at(4))
        // Version 5 restarts back at 0
        assertEquals(0, at(5)!!.count)
        // Version 6 increments one again
        assertEquals(1, at(6)!!.count)
    }

    @Test
    fun return_null_when_the_stream_does_not_exist_as_string_identity() {
        stringStore { it.projections { p -> p.add(HardDeletedStartAndStopProjection2(), ProjectionLifecycle.LIVE) } }

        assertNull(session.events.aggregateStream<HardDeletedStartAndStopAggregate2>(UUID.randomUUID().toString()))
    }

    @Test
    fun return_correct_data_at_version_as_string_identity() {
        stringStore { it.projections { p -> p.add(HardDeletedStartAndStopProjection2(), ProjectionLifecycle.LIVE) } }
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(HardDeletedStartAndStopAggregate2::class.java, streamId,
            Start(), Increment(), Increment(), End(), Restart(), Increment())
        session.saveChanges()

        fun at(version: Long): HardDeletedStartAndStopAggregate2? = session.events.aggregateStream(streamId, version)

        assertEquals(1, session.events.aggregateStream<HardDeletedStartAndStopAggregate2>(streamId)!!.count)
        assertEquals(0, at(1)!!.count)
        assertEquals(1, at(2)!!.count)
        assertEquals(2, at(3)!!.count)
        assertNull(at(4))
        assertEquals(0, at(5)!!.count)
        assertEquals(1, at(6)!!.count)
        assertEquals(streamId, at(6)!!.id)
    }

    // =========== Marten: Aggregation/when_finding_the_last_good_aggregation.cs

    @Test
    fun finding_last_aggregate_using_guid() {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleMaybeDeletedAggregate::class.java, streamId, AEvent(), BEvent(), CEvent(), DEvent(), DeleteYourself())
        session.saveChanges()

        assertNull(session.events.aggregateStream<SimpleMaybeDeletedAggregate>(streamId))

        val aggregateAt4 = session.events.aggregateStream<SimpleMaybeDeletedAggregate>(streamId, 4)
        assertNotNull(aggregateAt4)

        val lastGood = session.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(streamId)
        assertNotNull(lastGood)
        assertEquals(aggregateAt4, lastGood)
        assertEquals(4, lastGood!!.version)
        assertEquals(streamId, lastGood.id)

        session.events.append(streamId, DEvent(), DEvent())
        session.saveChanges()

        val newLastGood = session.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(streamId)!!
        assertEquals(2, newLastGood.dCount)
        assertEquals(0, newLastGood.aCount)
        assertEquals(0, newLastGood.bCount)
        assertEquals(0, newLastGood.cCount)
    }

    @Test
    fun finding_last_aggregate_using_string() {
        stringStore()
        val streamKey = UUID.randomUUID().toString()
        session.events.startStream(SimpleAsStringMaybeDeletedAggregate::class.java, streamKey, AEvent(), BEvent(), CEvent(), DEvent(), DeleteYourself())
        session.saveChanges()

        assertNull(session.events.aggregateStream<SimpleAsStringMaybeDeletedAggregate>(streamKey))

        val aggregateAt4 = session.events.aggregateStream<SimpleAsStringMaybeDeletedAggregate>(streamKey, 4)
        assertNotNull(aggregateAt4)

        val lastGood = session.events.aggregateStreamToLastKnown<SimpleAsStringMaybeDeletedAggregate>(streamKey)
        assertNotNull(lastGood)
        assertEquals(aggregateAt4, lastGood)

        session.events.append(streamKey, DEvent(), DEvent())
        session.saveChanges()

        val newLastGood = session.events.aggregateStreamToLastKnown<SimpleAsStringMaybeDeletedAggregate>(streamKey)!!
        assertEquals(2, newLastGood.dCount)
        assertEquals(0, newLastGood.aCount)
        assertEquals(0, newLastGood.bCount)
        assertEquals(0, newLastGood.cCount)
    }

    @Test
    fun a_version_past_the_end_of_the_stream_finds_nothing() {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleMaybeDeletedAggregate::class.java, streamId, AEvent(), BEvent())
        session.saveChanges()

        assertNull(session.events.aggregateStream<SimpleMaybeDeletedAggregate>(streamId, 3))
        assertNull(session.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(streamId, 3))
        assertEquals(1, session.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(streamId, 2)!!.bCount)
    }

    @Test
    fun does_not_rebuild_from_the_start_for_every_event_it_walks_back() {
        val streamId = UUID.randomUUID()
        val events = ArrayList<Any>(listOf(AEvent(), BEvent()))
        repeat(20) { events.add(DeleteYourself()) }
        session.events.startStream(CountingMaybeDeletedAggregate::class.java, streamId, events)
        session.saveChanges()

        CountingMaybeDeletedAggregate.appliedA.set(0)

        val lastGood = session.events.aggregateStreamToLastKnown<CountingMaybeDeletedAggregate>(streamId)!!
        assertEquals(1, lastGood.aCount)
        assertEquals(1, lastGood.bCount)
        // once in the fold forward and once in the build of the prefix it found
        assertTrue(CountingMaybeDeletedAggregate.appliedA.get() <= 2, "applied ${CountingMaybeDeletedAggregate.appliedA.get()} times")
    }

    // =========== Marten: Aggregation/when_doing_live_aggregations.cs

    @Test
    fun when_requesting_an_aggregate_for_an_invalid_version() {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent(), DEvent())
        session.saveChanges()

        val aggregate1 = session.events.aggregateStream<SimpleAggregate>(streamId)!!
        val aggregateAt4 = session.events.aggregateStream<SimpleAggregate>(streamId, version = 4)!!
        val aggregateAt5 = session.events.aggregateStream<SimpleAggregate>(streamId, version = 5)

        assertEquals(listOf(aggregate1.version, aggregate1.id, aggregate1.aCount, aggregate1.bCount, aggregate1.cCount, aggregate1.dCount),
            listOf(aggregateAt4.version, aggregateAt4.id, aggregateAt4.aCount, aggregateAt4.bCount, aggregateAt4.cCount, aggregateAt4.dCount))
        assertEquals(4, aggregateAt4.version)
        assertNull(aggregateAt5)
    }

    @Test
    fun when_requesting_an_aggregate_for_an_invalid_version_with_string_identifiers() {
        stringStore()
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(SimpleAggregateAsString::class.java, streamId, AEvent(), BEvent(), CEvent(), DEvent())
        session.saveChanges()

        val aggregate1 = session.events.aggregateStream<SimpleAggregateAsString>(streamId)!!
        val aggregateAt4 = session.events.aggregateStream<SimpleAggregateAsString>(streamId, version = 4)!!
        val aggregateAt5 = session.events.aggregateStream<SimpleAggregateAsString>(streamId, version = 5)

        assertEquals(listOf(aggregate1.id, aggregate1.aCount, aggregate1.bCount, aggregate1.cCount, aggregate1.dCount),
            listOf(aggregateAt4.id, aggregateAt4.aCount, aggregateAt4.bCount, aggregateAt4.cCount, aggregateAt4.dCount))
        assertNull(aggregateAt5)
    }

    // =========== Marten: Aggregation/time_travelling_samples.cs

    @Test
    fun TimeTravellingByDateTimeShouldReturnStateAtPointOfTime() {
        val hotelId = UUID.randomUUID()
        val singleRoomsCount = 5
        val doubleRoomsCount = 20
        val kingRoomsCount = 1

        fun appendEvent(vararg events: Any) {
            session.events.append(hotelId, *events)
            session.saveChanges()
        }

        appendEvent(HotelRoomsDefined(hotelId, mapOf(RoomType.Single to singleRoomsCount, RoomType.Double to doubleRoomsCount, RoomType.King to kingRoomsCount)))
        appendEvent(RoomBooked(hotelId, RoomType.Single), RoomBooked(hotelId, RoomType.Single), RoomBooked(hotelId, RoomType.Double), RoomBooked(hotelId, RoomType.King))

        // the time of the last event stored, as the database has it: under Quick the server's clock stamps an
        // append, and it is not this machine's
        val stored = session.events.fetchStream(hotelId)
        val pointOfTime: Instant = stored[stored.size - 1].timestamp()
        val specificVersion = session.events.fetchStreamState(hotelId)!!.version()
        Thread.sleep(20)

        appendEvent(GuestCheckedOut(hotelId, UUID.randomUUID(), RoomType.Single), GuestCheckedOut(hotelId, UUID.randomUUID(), RoomType.King))

        val roomsAvailabilityAtPointOfTime = session.events.aggregateStream<RoomsAvailability>(hotelId, timestamp = pointOfTime)!!
        assertEquals(hotelId, roomsAvailabilityAtPointOfTime.id)
        assertEquals(singleRoomsCount - 2, roomsAvailabilityAtPointOfTime.availableSingleRooms)
        assertEquals(doubleRoomsCount - 1, roomsAvailabilityAtPointOfTime.availableDoubleRooms)
        assertEquals(kingRoomsCount - 1, roomsAvailabilityAtPointOfTime.availableKingRooms)

        val roomsAvailabilityAtVersion = session.events.aggregateStream<RoomsAvailability>(hotelId, version = specificVersion)!!
        assertEquals(hotelId, roomsAvailabilityAtVersion.id)
        assertEquals(singleRoomsCount - 2, roomsAvailabilityAtVersion.availableSingleRooms)
        assertEquals(doubleRoomsCount - 1, roomsAvailabilityAtVersion.availableDoubleRooms)
        assertEquals(kingRoomsCount - 1, roomsAvailabilityAtVersion.availableKingRooms)

        // and now: every event
        val now = session.events.aggregateStream<RoomsAvailability>(hotelId)!!
        assertEquals(singleRoomsCount - 1, now.availableSingleRooms)
        assertEquals(kingRoomsCount, now.availableKingRooms)
    }

    // =========== Marten: Aggregation/aggregate_stream_into_samples.cs

    // No fact in Marten (the method has no [Fact]); what it says holds
    @Test
    fun AggregatingEmptyStreamIntoStateShouldNotReturnNullButState() {
        val notExistingStreamId = UUID.randomUUID()
        val state = FinancialAccount()

        assertNull(session.events.aggregateStream<FinancialAccount>(notExistingStreamId))
        assertSame(state, session.events.aggregateStream(notExistingStreamId, state = state))
    }

    @Test
    fun AggregatingStreamIntoShouldUseState() {
        val financialAccountId = UUID.randomUUID()
        session.events.append(financialAccountId,
            AccountingMonthOpened(financialAccountId, 10, 2021, BigDecimal.ZERO),
            InflowRecorded(financialAccountId, BigDecimal(100)),
            InflowRecorded(financialAccountId, BigDecimal(100)),
            InflowRecorded(financialAccountId, BigDecimal(100)),
            AccountingMonthClosed(financialAccountId, 10, 2021, BigDecimal(300)))
        session.saveChanges()

        val closedCashierShift = session.events.aggregateStream<FinancialAccount>(financialAccountId)!!
        val cashierShiftOpened = AccountingMonthOpened(closedCashierShift.id, 11, 2021, BigDecimal(300))
        closedCashierShift.apply(cashierShiftOpened)
        val openedCashierShift = closedCashierShift

        val repository = CashRegisterRepository(session)
        repository.store(openedCashierShift, cashierShiftOpened)

        val snapshot = session.load(FinancialAccount::class.java, financialAccountId)!!
        assertEquals(financialAccountId, snapshot.id)
        assertEquals(11, snapshot.currentMonth)
        assertEquals(2021, snapshot.currentYear)
        assertEquals(0, BigDecimal(300).compareTo(snapshot.balance))
        assertTrue(snapshot.isOpened)
        assertEquals(openedCashierShift.version, snapshot.version)

        session.events.append(financialAccountId,
            InflowRecorded(financialAccountId, BigDecimal(100)), InflowRecorded(financialAccountId, BigDecimal(100)), InflowRecorded(financialAccountId, BigDecimal(100)))
        session.saveChanges()

        val currentState = repository.get(financialAccountId)!!
        assertEquals(financialAccountId, currentState.id)
        assertEquals(11, currentState.currentMonth)
        assertEquals(2021, currentState.currentYear)
        assertEquals(0, BigDecimal(600).compareTo(currentState.balance))
        assertTrue(currentState.isOpened)
        assertEquals(openedCashierShift.version + 3, currentState.version)
    }

    // =========== Marten: Aggregation/live_aggregation_without_an_aggregate_identifier.cs

    private fun assertLetters(letters: CountOfLetters?) {
        assertNotNull(letters)
        assertEquals(listOf(1, 2, 1, 0), listOf(letters!!.aCount, letters.bCount, letters.cCount, letters.dCount))
    }

    @Test
    fun live_aggregation_with_guid_identifiers() {
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, AEvent(), BEvent(), BEvent(), CEvent())
        session.saveChanges()

        assertLetters(session.events.aggregateStream<CountOfLetters>(streamId))
        assertLetters(session.events.fetchForWriting(CountOfLetters::class.java, streamId).aggregate())
        assertLetters(session.events.fetchLatest<CountOfLetters>(streamId))
        assertLetters(session.events.aggregateStreamToLastKnown<CountOfLetters>(streamId))
    }

    @Test
    fun live_aggregation_with_string_identifiers() {
        stringStore()
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(streamId, AEvent(), BEvent(), BEvent(), CEvent())
        session.saveChanges()

        assertLetters(session.events.aggregateStream<CountOfLetters>(streamId))
        assertLetters(session.events.fetchForWriting(CountOfLetters::class.java, streamId).aggregate())
        assertLetters(session.events.fetchLatest<CountOfLetters>(streamId))
        assertLetters(session.events.aggregateStreamToLastKnown<CountOfLetters>(streamId))
    }

    // =========== Marten: Bugs/EventTypes/Bug_4178_nested_versioned_events_dispatch_to_wrong_projection_apply_overload.cs

    @Test
    fun classic_naming_dispatches_v1_and_v2_to_separate_apply_overloads() {
        storeOptions { it.events { e -> e.namingStyle(EventNamingStyle.CLASSIC_TYPE_NAME) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(VersionedCustomer::class.java, streamId,
            VersionedCustomerEvents.V1.CustomerCreated(streamId, "Alice"),
            VersionedCustomerEvents.V2.CustomerCreated(streamId, "Alice Updated", "alice@example.com"))
        session.saveChanges()

        val customer = session.events.aggregateStream<VersionedCustomer>(streamId)!!
        assertEquals(1, customer.v1ApplyCallCount, "V1 Apply must be called exactly once")
        assertEquals(1, customer.v2ApplyCallCount, "V2 Apply must be called exactly once")
        assertEquals("Alice Updated", customer.name)
        assertEquals("alice@example.com", customer.email)
    }

    @ParameterizedTest
    @EnumSource(EventNamingStyle::class, names = ["SMARTER_TYPE_NAME", "FULL_TYPE_NAME"])
    fun smarter_and_full_naming_also_dispatch_correctly(namingStyle: EventNamingStyle) {
        storeOptions { it.events { e -> e.namingStyle(namingStyle) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(VersionedCustomer::class.java, streamId,
            VersionedCustomerEvents.V1.CustomerCreated(streamId, "Alice"),
            VersionedCustomerEvents.V2.CustomerCreated(streamId, "Alice Updated", "alice@example.com"))
        session.saveChanges()

        val customer = session.events.aggregateStream<VersionedCustomer>(streamId)!!
        assertEquals(1, customer.v1ApplyCallCount)
        assertEquals(1, customer.v2ApplyCallCount)
        assertEquals("alice@example.com", customer.email)
    }

    // =========== Marten: schema_object_management.cs

    @Test
    fun should_not_create_tables_for_live_aggregations_when_registered_directly() {
        storeOptions { it.projections { p -> p.add(LiveOnlyAggregateProjection(), ProjectionLifecycle.LIVE) } }
        store.storage.applyAllConfiguredChangesToDatabase()
        val streamId = UUID.randomUUID()
        session.events.startStream(LiveOnlyAggregate::class.java, streamId, AEvent(), AEvent())
        session.saveChanges()

        // and aggregating the stream makes no storage for the aggregate either, although it has an id
        assertEquals(2, session.events.aggregateStream<LiveOnlyAggregate>(streamId)!!.aCount)
        assertEquals(streamId, session.events.aggregateStreamToLastKnown<LiveOnlyAggregate>(streamId)!!.id)
        assertEquals(0L, tablesNamed("mt_doc_liveonlyaggregate"))
        assertEquals(1L, tablesNamed("mt_events"))
    }

    // =========== The JVM's own, for what Marten's source says and no test of Marten's holds

    @Test
    fun a_starting_state_takes_the_events_from_a_version_and_the_bounds_of_a_read() {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent(), DEvent(), EEvent())
        session.saveChanges()

        val state = SimpleAggregate().also { it.aCount = 10 }
        val evolved = session.events.aggregateStream(streamId, state = state, fromVersion = 4)
        assertSame(state, evolved)
        assertEquals(listOf(10, 0, 0, 1, 1), listOf(state.aCount, state.bCount, state.cCount, state.dCount, state.eCount))
        // the version member is the last event's, and the id the stream's
        assertEquals(5, state.version)
        assertEquals(streamId, state.id)

        // from a version and up to one
        val window = session.events.aggregateStream<SimpleAggregate>(streamId, version = 4, fromVersion = 2)!!
        assertEquals(listOf(0, 1, 1, 1, 0), listOf(window.aCount, window.bCount, window.cCount, window.dCount, window.eCount))
        assertEquals(4, window.version)

        // no event from that version on: the state, untouched
        val untouched = SimpleAggregate()
        assertSame(untouched, session.events.aggregateStream(streamId, state = untouched, fromVersion = 6))
        assertEquals(0, untouched.version)
        assertEquals(UUID(0L, 0L), untouched.id)

        // Marten compares the version asked for with the last event read: past the end is null, state or no state
        assertNull(session.events.aggregateStream(streamId, version = 9, state = SimpleAggregate()))
    }

    @Test
    fun a_time_before_the_stream_is_no_aggregate_and_a_time_after_it_every_event() {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
        session.saveChanges()
        val first = session.events.fetchStream(streamId)[0].timestamp()

        assertNull(session.events.aggregateStream<SimpleAggregate>(streamId, timestamp = first.minusSeconds(60)))
        assertNull(session.events.aggregateStreamToLastKnown<SimpleAggregate>(streamId, timestamp = first.minusSeconds(60)))
        assertEquals(2, session.events.aggregateStream<SimpleAggregate>(streamId, timestamp = first.plusSeconds(60))!!.version)
        assertEquals(2, session.events.aggregateStreamToLastKnown<SimpleAggregate>(streamId, timestamp = first.plusSeconds(60))!!.version)
    }

    @Test
    fun the_last_known_aggregate_of_a_stream_that_never_had_one_is_null() {
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, DeleteYourself(), DeleteYourself())
        session.saveChanges()

        assertNull(session.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(streamId))
        assertNull(session.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(UUID.randomUUID()))
    }

    @Test
    fun a_long_version_member_and_a_read_only_id() {
        val streamId = UUID.randomUUID()
        session.events.startStream(LongVersioned::class.java, streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val all = session.events.aggregateStream<LongVersioned>(streamId)!!
        // the version of the last event read, whether the aggregate handles it or not
        assertEquals(3L, all.version)
        assertEquals(2, all.letters)
        // a read-only id is left as the aggregate's own code made it
        assertNull(all.id)
        assertEquals(2L, session.events.aggregateStream<LongVersioned>(streamId, 2)!!.version)
    }

    @Test
    fun an_aggregate_is_read_by_a_declared_stream_id_type_within_the_same_bounds() {
        storeOptions { it.events { e -> e.streamIdType(TripId::class.java) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleMaybeDeletedAggregate::class.java, streamId, AEvent(), BEvent(), DeleteYourself())
        session.saveChanges()
        val wrapped: Any = TripId(streamId)

        assertNull(session.events.aggregateStream(SimpleMaybeDeletedAggregate::class.java, wrapped))
        assertEquals(2, session.events.aggregateStream(SimpleMaybeDeletedAggregate::class.java, wrapped, 2)!!.version)
        assertEquals(1, session.events.aggregateStream(SimpleMaybeDeletedAggregate::class.java, wrapped, 2, null, null, 2)!!.bCount)
        assertEquals(2, session.events.aggregateStreamToLastKnown(SimpleMaybeDeletedAggregate::class.java, wrapped)!!.version)
        assertEquals(1, session.events.aggregateStreamToLastKnown(SimpleMaybeDeletedAggregate::class.java, wrapped, 1, null)!!.version)

        // a value of a type nobody declared is refused before anything is sent
        val refused = assertThrows(IllegalArgumentException::class.java) {
            session.events.aggregateStreamToLastKnown(SimpleMaybeDeletedAggregate::class.java, 7 as Any)
        }
        assertTrue(refused.message!!.contains("java.lang.Integer"), refused.message)
        assertFalse(refused.message!!.contains("7 "), refused.message)
    }

    @Test
    fun the_other_identitys_id_is_refused_as_on_every_read() {
        assertThrows(IllegalStateException::class.java) { session.events.aggregateStream<SimpleAggregate>("a-key", 2) }
        assertThrows(IllegalStateException::class.java) { session.events.aggregateStreamToLastKnown<SimpleAggregate>("a-key") }
        stringStore()
        assertThrows(IllegalStateException::class.java) { session.events.aggregateStream<SimpleAggregateAsString>(UUID.randomUUID(), 2) }
        assertThrows(IllegalStateException::class.java) { session.events.aggregateStreamToLastKnown<SimpleAggregateAsString>(UUID.randomUUID()) }
    }
}

class LiveAggregationTests : LiveAggregationTestsBase("events_live_aggregation", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickLiveAggregationTests : LiveAggregationTestsBase("events_live_aggregation_quick", EventAppendMode.QUICK)

/**
 * What a live aggregation sends, counted on the wire (#46), over ONE connection, in the schema
 * `events_live_aggregation_round_trips`: each call is one round trip, #44's bounded read of the stream and nothing
 * else, and a read-committed session holds no connection afterwards.
 */
class LiveAggregationRoundTripTests : StoreContext<LiveAggregationRoundTripsFixture>(LiveAggregationRoundTripsFixture::class.java) {
    private fun stored(): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use {
            it.events.startStream(SimpleMaybeDeletedAggregate::class.java, id, AEvent(), BEvent(), CEvent(), DeleteYourself(), DeleteYourself())
            it.saveChanges()
        }
    }

    private fun oneRoundTrip(what: String, work: () -> Unit) {
        WireCounter().use { wire ->
            work()
            assertEquals(1, wire.roundTrips(), what + ":\n" + wire.messages().joinToString("\n"))
        }
    }

    @Test
    fun every_live_aggregation_is_one_round_trip() {
        val id = stored()
        store.querySession().use { query ->
            oneRoundTrip("every event") { assertNull(query.events.aggregateStream<SimpleMaybeDeletedAggregate>(id)) }
            oneRoundTrip("up to a version") { assertEquals(2, query.events.aggregateStream<SimpleMaybeDeletedAggregate>(id, 2)!!.version) }
            oneRoundTrip("within every bound, onto a state") {
                assertEquals(3, query.events.aggregateStream(id, 3, Instant.now().plusSeconds(60), SimpleMaybeDeletedAggregate(), 2)!!.version)
            }
            oneRoundTrip("a version past the end") { assertNull(query.events.aggregateStream<SimpleMaybeDeletedAggregate>(id, 9)) }
            oneRoundTrip("a stream that is not stored") { assertNull(query.events.aggregateStream<SimpleMaybeDeletedAggregate>(UUID.randomUUID())) }
            // the walk back is in memory: the one read is the stream's
            oneRoundTrip("to the last known") { assertEquals(3, query.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(id)!!.version) }
            oneRoundTrip("to the last known, within bounds") { assertEquals(2, query.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(id, 2)!!.version) }
            assertEquals(7, query.requestCount)
        }
    }

    @Test
    fun a_document_session_holds_no_connection_between_its_aggregations() {
        val id = stored()
        store.lightweightSession().use { session ->
            val before = fixture.connection.checkouts()
            oneRoundTrip("up to a version") { session.events.aggregateStream<SimpleMaybeDeletedAggregate>(id, 2) }
            oneRoundTrip("to the last known") { session.events.aggregateStreamToLastKnown<SimpleMaybeDeletedAggregate>(id) }
            assertEquals(before + 2, fixture.connection.checkouts())
            assertEquals(2, session.requestCount)
            assertFalse(session.pendingChanges.hasOutstandingWork())
        }
    }
}

class LiveAggregationRoundTripsFixture : StoreFixture("events_live_aggregation_round_trips") {
    /** The one connection every session of the fixture's store works on. */
    val connection = SingleConnectionDataSource()

    override fun dataSource(): DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(AEvent::class.java, BEvent::class.java, CEvent::class.java, DeleteYourself::class.java)) }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        // the store's first use of the events checks their schema, on a connection of its own
        store.lightweightSession().use { it.events.startStream(UUID.randomUUID(), AEvent()); it.saveChanges() }
    }
}
