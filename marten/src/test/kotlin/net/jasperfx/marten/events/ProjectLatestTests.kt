package net.jasperfx.marten.events

import net.jasperfx.events.Event
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StorageConstants
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

class ReportCreated(var title: String = "")
class SectionAdded(var sectionName: String = "")
class ReportPublished

/** Marten's `Report`, with the methods of its own. */
class Report {
    var id: UUID = UUID(0L, 0L)
    var title: String = ""
    var sectionCount: Int = 0
    var published: Boolean = false

    @Suppress("UNUSED_PARAMETER") fun apply(e: SectionAdded) { sectionCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: ReportPublished) { published = true }

    companion object {
        @JvmStatic fun create(e: ReportCreated): Report = Report().also { it.title = e.title }
    }
}

/** Marten's `ReportProjection`. */
class ReportProjection : SingleStreamProjection<Report, UUID, Any>() {
    override fun evolve(snapshot: Report?, id: UUID, event: EventEnvelope<out Any>): Report? {
        val report = snapshot ?: Report()
        when (val data = event.data()) {
            is ReportCreated -> report.title = data.title
            is SectionAdded -> report.sectionCount++
            is ReportPublished -> report.published = true
        }
        return report
    }
}

/** Marten's `project_latest_tests` (#48). Its test of the async lifecycle waits for `daemon-core`. */
class ProjectLatestTests : OneOffConfigurationsContext("events_project_latest") {
    private fun live(): DocumentStore = storeOptions { }
    private fun inline(): DocumentStore = storeOptions { options ->
        options.projections { it.add(ReportProjection(), ProjectionLifecycle.INLINE) }
    }

    private fun committed(store: DocumentStore): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use { it.events.startStream(id, ReportCreated("Q1 Report"), SectionAdded("Revenue")); it.saveChanges() }
    }

    @Test
    fun live_projection_includes_pending_events() {
        live()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, ReportCreated("Q1 Report"), SectionAdded("Revenue"), SectionAdded("Costs"))
        val report = session.events.projectLatest<Report>(streamId)!!
        assertEquals("Q1 Report", report.title)
        assertEquals(2, report.sectionCount)
    }

    @Test
    fun inline_projection_includes_pending_events() {
        inline()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, ReportCreated("Q1 Report"), SectionAdded("Revenue"))
        val report = session.events.projectLatest<Report>(streamId)!!
        assertEquals("Q1 Report", report.title)
        assertEquals(1, report.sectionCount)
    }

    @Test
    fun inline_projection_stores_document_on_project_latest() {
        val store = inline()
        val streamId = committed(store)
        store.lightweightSession().use { session ->
            session.events.append(streamId, SectionAdded("Costs"), ReportPublished())
            val report = session.events.projectLatest<Report>(streamId)!!
            assertEquals(2, report.sectionCount)
            assertTrue(report.published)
            session.saveChanges()
        }
        store.querySession().use { query ->
            val report = query.load(Report::class.java, streamId)!!
            assertEquals(2, report.sectionCount)
            assertTrue(report.published)
        }
    }

    @Test
    fun no_pending_events_behaves_like_fetch_latest() {
        val store = inline()
        val streamId = committed(store)
        store.lightweightSession().use { session ->
            val projected = session.events.projectLatest<Report>(streamId)!!
            val fetched = session.events.fetchLatest<Report>(streamId)!!
            assertEquals(fetched.title, projected.title)
            assertEquals(fetched.sectionCount, projected.sectionCount)
        }
    }

    @Test
    fun live_projection_with_committed_and_pending_events() {
        val store = live()
        val streamId = committed(store)
        store.lightweightSession().use { session ->
            session.events.append(streamId, SectionAdded("Costs"), SectionAdded("Outlook"), ReportPublished())
            val report = session.events.projectLatest<Report>(streamId)!!
            assertEquals("Q1 Report", report.title)
            assertEquals(3, report.sectionCount)
            assertTrue(report.published)
        }
    }

    @Test
    fun returns_null_for_nonexistent_stream_with_no_pending_events() {
        live()
        assertNull(session.events.projectLatest<Report>(UUID.randomUUID()))
    }
}

class ShipmentStarted(var origin: String = "")
class ShipmentScanned(var location: String = "")

/** Marten's `Shipment`: it copies the metadata of the last event it applied. */
data class Shipment(
    var id: UUID = UUID(0L, 0L), var scans: Int = 0, var lastEventVersion: Long = 0, var lastModified: Instant? = null,
    var lastModifiedBy: String? = null, var correlationId: String? = null, var causationId: String? = null, var tenantId: String? = null,
) {
    fun apply(e: EventEnvelope<ShipmentScanned>) { scans++; track(e) }

    internal fun track(e: EventEnvelope<*>): Shipment = apply {
        lastEventVersion = e.version(); lastModified = e.timestamp(); lastModifiedBy = e.userName()
        correlationId = e.correlationId(); causationId = e.causationId(); tenantId = e.tenantId()
    }

    companion object {
        @JvmStatic fun create(e: EventEnvelope<ShipmentStarted>): Shipment = Shipment().track(e)
    }
}

/** Marten's `KeyedShipment`. */
data class KeyedShipment(
    var id: String = "", var scans: Int = 0, var lastEventVersion: Long = 0, var lastModified: Instant? = null, var lastModifiedBy: String? = null,
) {
    fun apply(e: EventEnvelope<ShipmentScanned>) { scans++; track(e) }

    internal fun track(e: EventEnvelope<*>): KeyedShipment = apply {
        lastEventVersion = e.version(); lastModified = e.timestamp(); lastModifiedBy = e.userName()
    }

    companion object {
        @JvmStatic fun create(e: EventEnvelope<ShipmentStarted>): KeyedShipment = KeyedShipment().track(e)
    }
}

data class ShipmentId(val value: UUID)

/** Marten's `TypedShipment`. */
data class TypedShipment(
    var id: ShipmentId? = null, var scans: Int = 0, var lastEventVersion: Long = 0, var lastModified: Instant? = null, var lastModifiedBy: String? = null,
) {
    fun apply(e: EventEnvelope<ShipmentScanned>) { scans++; track(e) }

    internal fun track(e: EventEnvelope<*>): TypedShipment = apply {
        lastEventVersion = e.version(); lastModified = e.timestamp(); lastModifiedBy = e.userName()
    }

    companion object {
        @JvmStatic fun create(e: EventEnvelope<ShipmentStarted>): TypedShipment = TypedShipment(ShipmentId(e.streamId())).track(e)
    }
}

/** A clock a test moves by hand. */
internal class SteppingClock(@Volatile private var now: Instant) : Clock() {
    fun advance(by: Duration) { now += by }
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = now
}

/**
 * Marten's `project_latest_for_commit_tests` (#48), by name, under the mode of the two JVM ones that takes the call.
 * The `Async` rows wait for `daemon-core`, the natural key for `natural-keys`, the global projection for the node
 * that builds one.
 */
class ProjectLatestForCommitTests : OneOffConfigurationsContext("events_project_latest_commit") {
    // Ticks below a microsecond, so a timestamp the call did not bring to PostgreSQL's precision differs from the stored one
    private val clock = SteppingClock(Instant.parse("2026-03-01T09:30:00.123456700Z"))
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun configure(mode: EventAppendMode = EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, more: (StoreOptions.Builder) -> Unit = {}): DocumentStore =
        storeOptions { options ->
            options.events {
                it.appendMode(mode).clock(clock).userNameEnabled(true).correlationIdEnabled(true).causationIdEnabled(true)
            }
            more(options)
        }

    private fun StoreOptions.Builder.register(type: Class<*>, lifecycle: ProjectionLifecycle) {
        if (lifecycle == ProjectionLifecycle.INLINE) projections { it.snapshot(type, SnapshotLifecycle.INLINE) }
    }

    private fun stamp(session: DocumentSession, suffix: String) {
        session.lastModifiedBy = "user-$suffix"
        session.correlationId = "correlation-$suffix"
        session.causationId = "causation-$suffix"
    }

    private fun startShipment(): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use { session ->
            stamp(session, "seed")
            session.events.startStream(Shipment::class.java, id, ShipmentStarted("York"), ShipmentScanned("Selby"))
            session.saveChanges()
        }
    }

    private inline fun <reified T : Any> shouldMatchTheCommit(returned: T?, id: UUID) = shouldMatchTheCommit(returned, id, StorageConstants.DEFAULT_TENANT_ID)

    private inline fun <reified T : Any> shouldMatchTheCommit(returned: T?, id: UUID, tenant: String) = store.lightweightSession(tenant).use { session ->
        val fromStoredEvents = session.events.aggregateStream<T>(id)
        assertNotNull(returned)
        assertEquals(fromStoredEvents, returned)
        assertEquals(fromStoredEvents, session.events.fetchLatest<T>(id))
    }

    @Test
    fun for_tenant_session_on_a_conjoined_store() {
        configure { options ->
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }.allDocumentsAreMultiTenanted()
            options.register(Shipment::class.java, ProjectionLifecycle.INLINE)
        }
        val id = UUID.randomUUID()
        store.lightweightSession("red").use { session ->
            stamp(session, "root")
            val blue = session.forTenant("blue")
            blue.events.startStream(Shipment::class.java, id, ShipmentStarted("York"), ShipmentScanned("Leeds"))
            val returned = blue.events.projectLatestForCommit<Shipment>(id)
            clock.advance(Duration.ofSeconds(5))
            session.saveChanges()

            // the root session saves, so the events carry its metadata
            assertEquals("blue", returned!!.tenantId)
            assertEquals("user-root", returned.lastModifiedBy)
            shouldMatchTheCommit(returned, id, "blue")
        }
    }

    enum class PendingShape { FETCH_FOR_WRITING, START_STREAM, APPEND_WITH_EXPECTED_VERSION }

    @ParameterizedTest
    @MethodSource("agreementCases")
    fun returns_the_aggregate_the_commit_writes(lifecycle: ProjectionLifecycle, shape: PendingShape, useIdentityMap: Boolean) {
        configure { options ->
            options.register(Shipment::class.java, lifecycle)
            options.events { it.useIdentityMapForAggregates(useIdentityMap) }
        }
        val id = if (shape == PendingShape.START_STREAM) UUID.randomUUID() else startShipment()
        store.lightweightSession().use { session ->
            stamp(session, "call")
            when (shape) {
                PendingShape.FETCH_FOR_WRITING -> session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
                PendingShape.START_STREAM -> session.events.startStream(Shipment::class.java, id, ShipmentStarted("York"), ShipmentScanned("Leeds"))
                PendingShape.APPEND_WITH_EXPECTED_VERSION -> session.events.appendExpectingVersion(id, 3, ShipmentScanned("Leeds"))
            }
            val returned = session.events.projectLatestForCommit<Shipment>(id)
            clock.advance(Duration.ofSeconds(5))
            session.saveChanges()
            shouldMatchTheCommit(returned, id)
        }
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun calling_again_after_another_append_covers_the_new_event(lifecycle: ProjectionLifecycle) {
        configure { it.register(Shipment::class.java, lifecycle) }
        val id = startShipment()
        store.lightweightSession().use { session ->
            stamp(session, "call")
            val stream = session.events.fetchForWriting<Shipment>(id)
            stream.appendOne(ShipmentScanned("Leeds"))

            val first = session.events.projectLatestForCommit<Shipment>(id)!!.copy()
            clock.advance(Duration.ofSeconds(1))
            assertEquals(first, session.events.projectLatestForCommit<Shipment>(id))

            stream.appendOne(ShipmentScanned("Hull"))
            clock.advance(Duration.ofSeconds(1))
            val third = session.events.projectLatestForCommit<Shipment>(id)!!
            assertEquals(first.scans + 1, third.scans)

            clock.advance(Duration.ofSeconds(5))
            session.saveChanges()
            shouldMatchTheCommit(third, id)
        }
    }

    @Test
    fun the_commit_keeps_the_values_the_call_assigned() {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            stamp(session, "call")
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
            val shipment = session.events.projectLatestForCommit<Shipment>(id)!!

            // everything the save would assign is different by the time it runs
            clock.advance(Duration.ofSeconds(5))
            stamp(session, "commit")
            session.saveChanges()

            assertEquals(3L, shipment.lastEventVersion)
            assertEquals("user-call", shipment.lastModifiedBy)
            val stored = storedEvents(id).last()
            assertEquals(3L, stored.version())
            assertEquals(shipment.lastModified, stored.timestamp())
            assertEquals(listOf("user-call", "correlation-call", "causation-call"), listOf(stored.userName(), stored.correlationId(), stored.causationId()))
            shouldMatchTheCommit(shipment, id)
        }
    }

    private fun storedEvents(id: UUID): List<EventEnvelope<*>> = store.querySession().use { it.events.fetchStream(id) }

    @Test
    fun session_metadata_unset_at_the_call_is_filled_at_commit() {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
            val returned = session.events.projectLatestForCommit<Shipment>(id)!!
            stamp(session, "commit")
            session.saveChanges()
            assertEquals(listOf(null, null, null), listOf(returned.lastModifiedBy, returned.correlationId, returned.causationId))
            store.querySession().use { query ->
                assertEquals(returned.copy(lastModifiedBy = "user-commit", correlationId = "correlation-commit", causationId = "causation-commit"),
                    query.events.aggregateStream<Shipment>(id))
            }
        }
    }

    // Npgsql cuts toward 2000-01-01, so before 2000 a time rounds up, not down; the last is written as infinity
    @ParameterizedTest
    @CsvSource(
        "1999-12-31T23:59:59.123456700Z,1999-12-31T23:59:59.123457Z",
        "2024-06-01T12:00:00.765432100Z,2024-06-01T12:00:00.765432Z",
        "9999-12-31T23:59:59.999999900Z,9999-12-31T23:59:59.999999900Z",
    )
    fun metadata_set_on_a_pending_event_is_kept(timestamp: Instant, stored: Instant) {
        configure()
        val id = UUID.randomUUID()
        val controlId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            stamp(session, "session")
            val action = session.events.startStream(Shipment::class.java, id, ShipmentStarted("York"), ShipmentScanned("Leeds"))
            action.events()[1].timestamp(timestamp)
            action.events()[1].userName("caller")
            // what the database stores for the same timestamp with no call involved
            session.events.startStream(Shipment::class.java, controlId, ShipmentStarted("York"), ShipmentScanned("Leeds")).events()[1].timestamp(timestamp)

            val returned = session.events.projectLatestForCommit<Shipment>(id)!!
            val atTheCall = action.events().map(Event<*>::timestamp)
            clock.advance(Duration.ofSeconds(5))
            session.saveChanges()

            assertEquals("caller", returned.lastModifiedBy)
            assertEquals(stored, returned.lastModified)
            assertEquals(atTheCall, storedEvents(id).map(EventEnvelope<*>::timestamp))
            assertEquals(stored, storedEvents(controlId)[1].timestamp())
            shouldMatchTheCommit(returned, id)
        }
    }

    @Test
    fun string_keyed_stream() {
        configure { options ->
            options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
            options.register(KeyedShipment::class.java, ProjectionLifecycle.INLINE)
        }
        val key = "shipment-" + UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(KeyedShipment::class.java, key, ShipmentStarted("York"), ShipmentScanned("Selby")); it.saveChanges() }
        val returned = store.lightweightSession().use { session ->
            stamp(session, "call")
            session.events.fetchForWriting<KeyedShipment>(key).appendOne(ShipmentScanned("Leeds"))
            session.events.projectLatestForCommit<KeyedShipment>(key).also { clock.advance(Duration.ofSeconds(5)); session.saveChanges() }
        }
        store.lightweightSession().use { query ->
            val fromStoredEvents = query.events.aggregateStream<KeyedShipment>(key)
            assertNotNull(returned)
            assertEquals(fromStoredEvents, returned)
            assertEquals(fromStoredEvents, query.events.fetchLatest<KeyedShipment>(key))
        }
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun strong_typed_id_aggregate(lifecycle: ProjectionLifecycle) {
        configure { it.register(TypedShipment::class.java, lifecycle) }
        val id = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(TypedShipment::class.java, id, ShipmentStarted("York"), ShipmentScanned("Selby")); it.saveChanges() }
        store.lightweightSession().use { session ->
            stamp(session, "call")
            session.events.fetchForWriting<TypedShipment>(id).appendOne(ShipmentScanned("Leeds"))
            val returned = session.events.projectLatestForCommit<TypedShipment>(ShipmentId(id))
            clock.advance(Duration.ofSeconds(5))
            session.saveChanges()
            shouldMatchTheCommit(returned, id)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun without_pending_events_it_is_fetch_latest(alwaysEnforceConsistency: Boolean) {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            val nothingPending = session.events.projectLatestForCommit<Shipment>(id)
            session.events.fetchForWriting<Shipment>(id).alwaysEnforceConsistency(alwaysEnforceConsistency)
            val nothingAppended = session.events.projectLatestForCommit<Shipment>(id)
            session.saveChanges()

            store.lightweightSession().use { query ->
                val latest = query.events.fetchLatest<Shipment>(id)
                assertNotNull(latest)
                assertEquals(latest, nothingPending)
                assertEquals(latest, nothingAppended)
                assertEquals(2L, query.events.fetchStreamState(id)!!.version())
            }
        }
    }

    @Test
    fun starting_a_stream_whose_id_already_exists() {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            session.events.startStream(Shipment::class.java, id, ShipmentScanned("Leeds"))
            session.events.fetchForWriting<Shipment>(id)
            assertNotNull(session.events.projectLatestForCommit<Shipment>(id))
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }
    }

    @ParameterizedTest
    @CsvSource("QUICK,EventAppendMode.QUICK", "QUICK_WITH_SERVER_TIMESTAMPS,fetchForWriting()")
    fun refuses_without_touching_the_pending_events(mode: EventAppendMode, reason: String) {
        configure(mode)
        val id = startShipment()
        store.lightweightSession().use { session ->
            stamp(session, "call")
            // Quick refuses even a version-guarded stream; an append with no expected version is refused in either mode
            val action = if (mode == EventAppendMode.QUICK) session.events.appendExpectingVersion(id, 3, ShipmentScanned("Leeds"))
            else session.events.append(id, ShipmentScanned("Leeds"))
            val expectedVersion = action.expectedVersionOnServer()
            val untouched = metadataOf(action.events().single())

            val refused = assertThrows(IllegalStateException::class.java) { session.events.projectLatestForCommit<Shipment>(id) }
            assertTrue(refused.message!!.contains(reason), refused.message)
            assertEquals(untouched, metadataOf(action.events().single()))
            assertEquals(0L, action.events().single().version())
            assertEquals(listOf(expectedVersion), listOf(action.expectedVersionOnServer()))

            // so the save assigns everything itself, as it would have without the call
            clock.advance(Duration.ofSeconds(5))
            stamp(session, "commit")
            session.saveChanges()

            val stored = storedEvents(id).last()
            assertEquals(3L, stored.version())
            assertEquals(listOf("user-commit", "correlation-commit", "causation-commit"), listOf(stored.userName(), stored.correlationId(), stored.causationId()))
            if (mode != EventAppendMode.QUICK) assertEquals(clock.instant().minusNanos(700), stored.timestamp())
        }
    }

    private fun metadataOf(e: Event<*>): List<Any?> = listOf(e.version(), e.timestamp(), e.userName(), e.correlationId(), e.causationId())

    private fun competingScan(id: UUID) = store.lightweightSession().use { it.events.append(id, ShipmentScanned("Elsewhere")); it.saveChanges() }

    enum class GuardChange { FETCH_FOR_WRITING_AGAIN, APPEND_WITH_EXPECTED_VERSION, APPEND_OPTIMISTIC, APPEND_EXCLUSIVE }

    private fun changeExpectedVersion(session: DocumentSession, id: UUID, change: GuardChange) {
        when (change) {
            GuardChange.FETCH_FOR_WRITING_AGAIN -> session.events.fetchForWriting<Shipment>(id)
            // two events pending, ending at version 5, so the stream is expected at version 3
            GuardChange.APPEND_WITH_EXPECTED_VERSION -> session.events.appendExpectingVersion(id, 5, ShipmentScanned("Hull"))
            GuardChange.APPEND_OPTIMISTIC -> session.events.appendOptimistic(id, ShipmentScanned("Hull"))
            GuardChange.APPEND_EXCLUSIVE -> session.events.appendExclusive(id, ShipmentScanned("Hull"))
        }
    }

    private fun versionOf(id: UUID): Long = store.querySession().use { it.events.fetchStreamState(id)!!.version() }

    @ParameterizedTest
    @EnumSource(GuardChange::class)
    fun commit_refuses_a_stream_whose_expected_version_changed_after_the_call(change: GuardChange) {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            stamp(session, "call")
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
            session.events.projectLatestForCommit<Shipment>(id)
            competingScan(id)
            changeExpectedVersion(session, id, change)

            val refused = assertThrows(InvalidStreamOperationException::class.java) { session.saveChanges() }
            assertTrue(refused.message!!.contains("projectLatestForCommit() again"), refused.message)
        }
        assertEquals(3L, versionOf(id))
    }

    @ParameterizedTest
    @EnumSource(GuardChange::class)
    fun calling_again_after_the_expected_version_changed_lets_the_commit_through(change: GuardChange) {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            stamp(session, "call")
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
            session.events.projectLatestForCommit<Shipment>(id)
            competingScan(id)
            changeExpectedVersion(session, id, change)

            val returned = session.events.projectLatestForCommit<Shipment>(id)
            clock.advance(Duration.ofSeconds(5))
            session.saveChanges()
            shouldMatchTheCommit(returned, id)
        }
    }

    @Test
    fun appending_to_the_guarded_stream_after_the_call_still_commits() {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting<Shipment>(id)
            stream.appendOne(ShipmentScanned("Leeds"))
            val returned = session.events.projectLatestForCommit<Shipment>(id)!!
            stream.appendOne(ShipmentScanned("Hull"))
            session.saveChanges()

            val stored = session.events.aggregateStream<Shipment>(id)!!
            assertEquals(returned.scans + 1, stored.scans)
            assertEquals(4L, stored.lastEventVersion)
        }
    }

    @Test
    fun a_session_that_never_called_is_free_to_fetch_for_writing_again() {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
            competingScan(id)
            session.events.fetchForWriting<Shipment>(id)
            session.saveChanges()
        }
        assertEquals(4L, versionOf(id))
    }

    @Test
    fun ejecting_the_pending_changes_forgets_the_call() {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
            session.events.projectLatestForCommit<Shipment>(id)
            session.ejectAllPendingChanges()
            competingScan(id)
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Hull"))
            session.saveChanges()
        }
        assertEquals(4L, versionOf(id))
    }

    private fun eventStorage(): List<Any?> {
        assertTrue(store.tombstones.awaitPending())
        return listOf(rows.count("mt_streams"), rows.count("mt_events"), rows.select("last_value", "mt_events_sequence")[0][0])
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun a_refused_commit_sends_nothing_to_the_database(afterAFailedCommit: Boolean) {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
            session.events.projectLatestForCommit<Shipment>(id)
            competingScan(id)
            if (afterAFailedCommit) assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
            session.events.fetchForWriting<Shipment>(id)

            val before = eventStorage()
            assertEquals(0, WireCounter.roundTripsOf { assertThrows(InvalidStreamOperationException::class.java) { session.saveChanges() } })
            assertEquals(before, eventStorage())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun retrying_on_the_same_session_after_a_failed_commit(callAgain: Boolean) {
        configure()
        val id = startShipment()
        store.lightweightSession().use { session ->
            stamp(session, "call")
            session.events.fetchForWriting<Shipment>(id).appendOne(ShipmentScanned("Leeds"))
            session.events.projectLatestForCommit<Shipment>(id)
            // a competing commit with the expected version left alone is the usual concurrency failure
            competingScan(id)
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
            session.events.fetchForWriting<Shipment>(id)

            if (!callAgain) {
                assertThrows(InvalidStreamOperationException::class.java) { session.saveChanges() }
                return
            }
            // Marten's quick modes fail this save again, with or without the call: its session still holds the event
            // statements of the failed save and sends them with the new ones. A JVM save builds them anew each time
            val returned = session.events.projectLatestForCommit<Shipment>(id)
            session.saveChanges()
            shouldMatchTheCommit(returned, id)
        }
    }

    companion object {
        @JvmStatic
        fun agreementCases(): List<Array<Any>> = listOf(ProjectionLifecycle.LIVE, ProjectionLifecycle.INLINE).flatMap { lifecycle ->
            PendingShape.entries.flatMap { shape -> listOf(true, false).map { map -> arrayOf<Any>(lifecycle, shape, map) } }
        }
    }
}
