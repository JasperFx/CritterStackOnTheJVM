package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceSnapshotLifecycleExtFixture
import net.jasperfx.marten.compliance.fixture.ComplianceSnapshotLifecycleFixture
import net.jasperfx.marten.compliance.fixture.ComplianceSnapshotLifecycleExtQuickFixture
import net.jasperfx.marten.compliance.fixture.ComplianceSnapshotLifecycleQuickFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.BeforeEach
import net.jasperfx.marten.events.aggregateStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- Snapshot lifecycle events and aggregate ----

data class ParcelShipped(val destination: String)

data class ParcelScanned(val location: String)

class ParcelDelivered

/** One aggregate, folded the same way whichever lifecycle persists it. */
class ParcelSnapshot {
    var id: UUID = UUID(0L, 0L)
    var destination: String = ""
    var scans: MutableList<String> = ArrayList()
    var delivered: Boolean = false

    fun apply(e: ParcelScanned) { scans.add(e.location) }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: ParcelDelivered) { delivered = true }

    companion object {
        @JvmStatic
        fun create(e: ParcelShipped): ParcelSnapshot = ParcelSnapshot().also { it.destination = e.destination }
    }
}

/** jasperfx#1472: an event no snapshot here handles. */
data class ParcelLabelPrinted(val printer: String)

/** jasperfx#1472: withdraws a parcel, which deletes a [WithdrawableParcel] once it has been scanned enough. */
class ParcelWithdrawn

/** jasperfx#1472: a second aggregate over the same parcel streams, so one save feeds two inline snapshots. */
class ParcelRoute {
    var id: UUID = UUID(0L, 0L)
    var stops: MutableList<String> = ArrayList()

    fun apply(e: ParcelScanned) { stops.add(e.location) }

    companion object {
        @JvmStatic
        fun create(e: ParcelShipped): ParcelRoute = ParcelRoute().also { it.stops.add(e.destination) }
    }
}

/** jasperfx#1472: an aggregate with a conventional `version` member the store stamps. */
class VersionedParcel {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var scans: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: ParcelScanned) { scans++ }

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: ParcelShipped): VersionedParcel = VersionedParcel()
    }
}

/**
 * jasperfx#1472: an aggregate whose `shouldDelete` depends on its own state, like Marten's `SometimesDeletes`
 * projection.
 */
class WithdrawableParcel {
    var id: UUID = UUID(0L, 0L)
    var scans: Int = 0

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: ParcelScanned) { scans++ }

    @Suppress("UNUSED_PARAMETER")
    fun shouldDelete(e: ParcelWithdrawn): Boolean = scans >= 3

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: ParcelShipped): WithdrawableParcel = WithdrawableParcel()
    }
}

/**
 * Equivalence across the snapshot lifecycles, the inline half: the same aggregate registered inline, or folded live,
 * must produce the same state. JasperFx.Events.ComplianceTests' `Suites/SnapshotLifecycleCompliance.cs` at JasperFx
 * 3.35.0.
 *
 * An inline snapshot is readable the moment its transaction commits. The facts on the asynchronous lifecycle wait
 * for the daemon.
 *
 * The suite's own configuration is [ComplianceSnapshotLifecycleFixture]; the facts of jasperfx#1472 ask for the
 * extended one, [ComplianceSnapshotLifecycleExtFixture], as in C#.
 */
abstract class SnapshotLifecycleComplianceBase<F : StoreFixture>(fixtureType: Class<F>) : EventStoreComplianceSuite<F>(fixtureType) {

    private val story: List<Any> = listOf(ParcelShipped("Rivendell"), ParcelScanned("Bree"), ParcelScanned("Weathertop"), ParcelDelivered())

    private fun aParcel(vararg events: Any): UUID {
        val streamId = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(ParcelSnapshot::class.java, streamId, if (events.isEmpty()) story else events.toList())
            session.saveChanges()
        }
        return streamId
    }

    private fun shouldMatchTheStory(snapshot: ParcelSnapshot?, streamId: UUID): ParcelSnapshot {
        val found = shouldNotBeNull(snapshot)
        assertEquals(streamId, found.id)
        assertEquals("Rivendell", found.destination)
        assertEquals(listOf("Bree", "Weathertop"), found.scans)
        assertTrue(found.delivered)
        return found
    }

    @Test
    fun an_inline_snapshot_matches_the_live_fold() {
        val streamId = aParcel()

        val query = openSession()

        val persisted = shouldMatchTheStory(query.load(ParcelSnapshot::class.java, streamId), streamId)

        // Same events, folded on demand rather than read back.
        val live = shouldMatchTheStory(query.events.aggregateStream<ParcelSnapshot>(streamId), streamId)

        assertEquals(live.scans, persisted.scans)
        assertEquals(live.delivered, persisted.delivered)
        assertEquals(live.destination, persisted.destination)
    }

    @Test
    fun an_inline_snapshot_is_readable_as_soon_as_it_commits() {
        val streamId = aParcel()

        // No daemon, no waiting: that is what inline means.
        val query = openSession()
        assertNotNull(query.load(ParcelSnapshot::class.java, streamId))
    }

    @Test
    fun a_snapshot_keeps_up_with_events_appended_after_it_was_created() {
        val streamId = aParcel(ParcelShipped("Rivendell"), ParcelScanned("Bree"))

        openSession().use { session ->
            session.events.append(streamId, ParcelScanned("Weathertop"), ParcelDelivered())
            session.saveChanges()
        }

        val query = openSession()
        shouldMatchTheStory(query.load(ParcelSnapshot::class.java, streamId), streamId)
    }

    // ---- Inline snapshot behaviour beyond equivalence (jasperfx#1472) ----

    private fun start(vararg events: Any): UUID = start(events.toList())

    private fun start(events: List<Any>): UUID {
        val streamId = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(streamId, events)
            session.saveChanges()
        }
        return streamId
    }

    private fun append(streamId: UUID, vararg events: Any) {
        openSession().use { session ->
            session.events.append(streamId, *events)
            session.saveChanges()
        }
    }

    // Marten: inline_aggregation_by_stream_with_multiples.run_multiple_aggregates_sync and run_multiple_aggregates_async
    @Test
    fun one_save_feeds_every_inline_snapshot_over_the_stream(extended: ComplianceSnapshotLifecycleExtFixture) {
        use(extended)

        val streamId = start(story)

        val query = openSession()
        shouldMatchTheStory(query.load(ParcelSnapshot::class.java, streamId), streamId)

        val route = shouldNotBeNull(query.load(ParcelRoute::class.java, streamId))
        assertEquals(listOf("Rivendell", "Bree", "Weathertop"), route.stops)
    }

    // Marten: Bug_1723_inline_projections_get_cut_off.big_streams
    @Test
    fun an_inline_snapshot_folds_every_event_of_a_long_stream(extended: ComplianceSnapshotLifecycleExtFixture) {
        use(extended)

        val first = ArrayList<Any>()
        first.add(ParcelShipped("Rivendell"))
        repeat(20) {
            first.add(ParcelScanned("A"))
            first.add(ParcelScanned("B"))
            first.add(ParcelScanned("C"))
        }

        val second = ArrayList<Any>()
        second.add(ParcelShipped("Mordor"))
        repeat(100) {
            second.add(ParcelScanned("D"))
            second.add(ParcelLabelPrinted("Laser"))
            second.add(ParcelScanned("E"))
        }

        val firstId = UUID.randomUUID()
        val secondId = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(firstId, first)
            session.events.startStream(secondId, second)
            session.saveChanges()
        }

        val query = openSession()
        assertEquals(60, query.load(VersionedParcel::class.java, firstId)!!.scans)
        assertEquals(200, query.load(VersionedParcel::class.java, secondId)!!.scans)
        assertEquals(201, query.load(ParcelRoute::class.java, secondId)!!.stops.size)
    }

    // Marten: using_event_filtering_within_inline_aggregations.single_stream_projection_running_inline_only_applies_to_matching_events
    @Test
    fun a_stream_with_no_event_an_aggregate_handles_gets_no_snapshot_of_it(extended: ComplianceSnapshotLifecycleExtFixture) {
        use(extended)

        val unrelated = start(ParcelLabelPrinted("Laser"), ParcelLabelPrinted("Inkjet"))

        val query = openSession()
        assertNull(query.load(ParcelSnapshot::class.java, unrelated))
        assertNull(query.load(ParcelRoute::class.java, unrelated))
    }

    // Marten: using_event_filtering_within_inline_aggregations.completely_ignore_event_that_does_not_apply_with_conventional_apply
    @Test
    fun an_unhandled_event_anywhere_in_the_stream_is_ignored(extended: ComplianceSnapshotLifecycleExtFixture) {
        use(extended)

        val last = start(ParcelShipped("Rivendell"), ParcelScanned("Bree"), ParcelLabelPrinted("Laser"))
        val first = start(ParcelLabelPrinted("Laser"), ParcelShipped("Rivendell"), ParcelScanned("Bree"))

        val query = openSession()
        assertEquals(listOf("Bree"), query.load(ParcelSnapshot::class.java, last)!!.scans)
        assertEquals(listOf("Bree"), query.load(ParcelSnapshot::class.java, first)!!.scans)
    }

    // Marten: setting_version_number_on_aggregate.set_on_live_aggregation and set_on_inline_single_stream_aggregation
    @Test
    fun the_version_member_is_stamped_live_and_inline(extended: ComplianceSnapshotLifecycleExtFixture) {
        use(extended)

        val streamId = start(ParcelShipped("Rivendell"), ParcelScanned("Bree"), ParcelScanned("Weathertop"))

        val query = openSession()
        assertEquals(3, query.load(VersionedParcel::class.java, streamId)!!.version)

        val live = shouldNotBeNull(query.events.aggregateStream<VersionedParcel>(streamId))
        assertEquals(3, live.version)
        assertEquals(2, live.scans)
    }

    // Marten: Bug_6230_quick_append_inline_snapshot_version
    @Test
    fun a_plain_append_moves_the_inline_snapshot_version_with_the_stream(extended: ComplianceSnapshotLifecycleExtFixture) {
        use(extended)

        val streamId = start(ParcelShipped("Rivendell"))

        openSession().use { query -> assertEquals(1, query.load(VersionedParcel::class.java, streamId)!!.version) }

        append(streamId, ParcelScanned("Bree"))

        openSession().use { query ->
            val doc = query.load(VersionedParcel::class.java, streamId)!!
            assertEquals(2L, query.events.fetchStreamState(streamId)!!.version())
            assertEquals(1, doc.scans)
            assertEquals(2, doc.version)
            assertEquals(2, query.events.fetchLatest(VersionedParcel::class.java, streamId)!!.version)
        }

        append(streamId, ParcelScanned("Weathertop"), ParcelScanned("Moria"))

        openSession().use { query ->
            val doc = query.load(VersionedParcel::class.java, streamId)!!
            assertEquals(3, doc.scans)
            assertEquals(4, doc.version)
        }
    }

    // Marten: when_doing_inline_per_stream_aggregations_with_Guid_stream_identity.maybe_delete_negative
    @Test
    fun a_should_delete_that_answers_false_keeps_the_inline_snapshot(extended: ComplianceSnapshotLifecycleExtFixture) {
        use(extended)

        val streamId = start(ParcelShipped("Rivendell"), ParcelScanned("Bree"), ParcelWithdrawn())

        val query = openSession()
        assertNotNull(query.load(WithdrawableParcel::class.java, streamId))
    }

    // Marten: when_doing_inline_per_stream_aggregations_with_Guid_stream_identity.maybe_delete_positive
    @Test
    fun a_should_delete_that_answers_true_removes_the_inline_snapshot(extended: ComplianceSnapshotLifecycleExtFixture) {
        use(extended)

        val sameSave = start(ParcelShipped("Rivendell"), ParcelScanned("A"), ParcelScanned("B"), ParcelScanned("C"), ParcelWithdrawn())

        val laterSave = start(ParcelShipped("Rivendell"), ParcelScanned("A"), ParcelScanned("B"), ParcelScanned("C"))

        openSession().use { query ->
            assertNull(query.load(WithdrawableParcel::class.java, sameSave))
            assertNotNull(query.load(WithdrawableParcel::class.java, laterSave))
        }

        append(laterSave, ParcelWithdrawn())

        openSession().use { query ->
            assertNull(query.load(WithdrawableParcel::class.java, laterSave))
        }
    }
}

/** The suite in the JVM's default append mode. */
class SnapshotLifecycleCompliance :
    SnapshotLifecycleComplianceBase<ComplianceSnapshotLifecycleFixture>(ComplianceSnapshotLifecycleFixture::class.java)

/**
 * The suite a second time under the `Quick` append mode: C#'s `quick_append_snapshot_lifecycle_compliance` (the
 * `AppendModeAxis`, jasperfx#1467), which replaced Marten's `Bug_3310_inline_projections_with_quick_append` and
 * `Bug_6230_quick_append_inline_snapshot_version`.
 */
class QuickAppendSnapshotLifecycleCompliance :
    SnapshotLifecycleComplianceBase<ComplianceSnapshotLifecycleQuickFixture>(ComplianceSnapshotLifecycleQuickFixture::class.java) {
    private lateinit var extended: StoreFixture

    @BeforeEach
    fun theQuickAxis(extended: ComplianceSnapshotLifecycleExtQuickFixture) { this.extended = extended }

    override fun onAxis(configuration: StoreFixture): StoreFixture =
        if (configuration is ComplianceSnapshotLifecycleExtFixture) extended else configuration
}
