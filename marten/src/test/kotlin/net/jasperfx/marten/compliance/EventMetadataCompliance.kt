package net.jasperfx.marten.compliance

import net.jasperfx.events.Event
import net.jasperfx.events.StreamAction
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.compliance.fixture.ComplianceEventMetadataAllFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventMetadataFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventMetadataNoneFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventMetadataAllQuickFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventMetadataNoneQuickFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventMetadataQuickFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

data class ShipmentBooked(val reference: String = "")
data class ShipmentDispatched(val at: Instant = Instant.EPOCH)

/**
 * The envelope a store hands back around an event's body (identity, per-stream version, store-wide sequence,
 * timestamp, type name, tenant, headers), and the opt-in metadata: JasperFx.Events.ComplianceTests'
 * `Suites/EventMetadataCompliance.cs` at JasperFx 3.35.0.
 *
 * The C# suite's own configuration is the schema `compliance_event_metadata` with headers on; its facts on the
 * opt-in columns run on `compliance_event_metadata_all` (correlation and causation, user name, headers) and
 * `compliance_event_metadata_none`.
 *
 * In its default append mode the JVM's store takes its timestamps from the application's clock, so both
 * timestamp-override facts run (`SupportsEventTimestampOverrides`); under the `Quick` mode they are skipped, as in
 * C#. A session carries headers (`SupportsSessionHeaders`).
 */
abstract class EventMetadataComplianceBase<F : StoreFixture>(fixtureType: Class<F>) : EventStoreComplianceSuite<F>(fixtureType) {
    private fun startThreeEventStream(session: DocumentSession, alter: (StreamAction) -> Unit = {}): UUID {
        val streamId = UUID.randomUUID()
        val action = session.events.startStream(streamId, ShipmentBooked("SHP-1"), ShipmentDispatched(Instant.now()), ShipmentBooked("SHP-2"))
        alter(action)
        session.saveChanges()
        return streamId
    }

    private fun typeNameOf(type: Class<*>): String = store.events.registry.eventMappingFor(type).eventTypeName()

    /** C#'s `DateTime.Today.AddHours(-1).ToUniversalTime()`: an instant with nothing below the second. */
    private fun anHourBeforeToday(): Instant =
        LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().minus(1, ChronoUnit.HOURS)

    @Test
    fun the_envelope_is_fully_populated_after_a_round_trip() {
        val streamId = UUID.randomUUID()
        val before = Instant.now().minus(1, ChronoUnit.MINUTES)

        val session = openSession()
        session.events.startStream(streamId, ShipmentBooked("SHP-1"))
        session.saveChanges()

        val event = session.events.fetchStream(streamId).single()

        assertNotNull(event.id())
        assertNotEquals(UUID(0L, 0L), event.id())
        assertEquals(streamId, event.streamId())
        assertEquals(1L, event.version())
        assertTrue(event.sequence() > 0)
        assertTrue(event.data() is ShipmentBooked)
        assertEquals(ShipmentBooked::class.java, event.eventType())
        assertEquals(typeNameOf(ShipmentBooked::class.java), event.eventTypeName())
        // C#'s DotNetTypeName: the JVM keeps the Java class name in that column
        assertFalse(event.javaTypeName().isNullOrEmpty())
        assertFalse(event.isArchived)

        assertTrue(event.timestamp().isAfter(before))
    }

    @Test
    fun version_is_per_stream_and_one_based() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(first, ShipmentBooked("A-1"), ShipmentBooked("A-2"))
        session.events.startStream(second, ShipmentBooked("B-1"))
        session.saveChanges()

        assertEquals(listOf(1L, 2L), session.events.fetchStream(first).map { it.version() })
        // Restarts at 1 for a different stream: the version is not the store-wide counter.
        assertEquals(1L, session.events.fetchStream(second).single().version())
    }

    @Test
    fun sequence_is_store_global_and_monotonic_across_streams() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(first, ShipmentBooked("A-1"))
        session.saveChanges()

        session.events.startStream(second, ShipmentBooked("B-1"))
        session.saveChanges()

        assertTrue(session.events.fetchStream(second).single().sequence() > session.events.fetchStream(first).single().sequence())
    }

    @Test
    fun timestamps_advance_with_the_stream() {
        val streamId = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(streamId, ShipmentBooked("SHP-1"))
        session.saveChanges()

        Thread.sleep(50)

        session.events.append(streamId, ShipmentDispatched(Instant.now()))
        session.saveChanges()

        val events = session.events.fetchStream(streamId)

        assertTrue(events[1].timestamp().isAfter(events[0].timestamp()))
        // Ordering by timestamp agrees with ordering by sequence within one stream.
        assertEquals(events.sortedBy { it.sequence() }.map { it.sequence() }, events.sortedBy { it.timestamp() }.map { it.sequence() })
    }

    @Test
    fun event_type_name_matches_the_registry() {
        val streamId = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(streamId, ShipmentBooked("SHP-1"), ShipmentDispatched(Instant.now()))
        session.saveChanges()

        val events = session.events.fetchStream(streamId)

        assertEquals(typeNameOf(ShipmentBooked::class.java), events[0].eventTypeName())
        assertEquals(typeNameOf(ShipmentDispatched::class.java), events[1].eventTypeName())
        assertNotEquals(events[0].eventTypeName(), events[1].eventTypeName())
    }

    @Test
    fun headers_survive_the_round_trip() {
        val streamId = UUID.randomUUID()

        val session = openSession()
        val wrapped = session.events.buildEvent(ShipmentBooked("SHP-1"))
        wrapped.withHeader("origin", "compliance")
        wrapped.withHeader("attempt", 3)
        session.events.startStream(streamId, wrapped)
        session.saveChanges()

        val stored = session.events.fetchStream(streamId).single()

        assertEquals("compliance", shouldNotBeNull(stored.header("origin")).toString())
        assertEquals("3", shouldNotBeNull(stored.header("attempt")).toString())
    }

    @Test
    fun an_event_without_headers_reports_no_header_rather_than_throwing() {
        val streamId = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(streamId, ShipmentBooked("SHP-1"))
        session.saveChanges()

        assertNull(session.events.fetchStream(streamId).single().header("nope"))
    }

    @Test
    fun events_carry_the_default_tenant_in_a_single_tenant_store() {
        val streamId = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(streamId, ShipmentBooked("SHP-1"))
        session.saveChanges()

        assertFalse(session.events.fetchStream(streamId).single().tenantId().isNullOrEmpty())
    }

    // ---- opt-in metadata (jasperfx#1472) ----

    @Test
    fun the_typed_event_wrapper_exposes_the_same_metadata() {
        val streamId = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(streamId, ShipmentBooked("SHP-1"))
        session.saveChanges()

        val stored = session.events.fetchStream(streamId).single()
        val typed = shouldNotBeNull(session.events.load(ShipmentBooked::class.java, stored.id()))

        assertEquals(stored.id(), typed.id())
        assertEquals(stored.version(), typed.version())
        assertEquals(stored.sequence(), typed.sequence())
        assertEquals(stored.streamId(), typed.streamId())
        assertEquals("SHP-1", typed.data().reference)
    }

    // Marten: flexible_event_metadata.check_metadata_correlation_id_enabled, check_metadata_causation_id_enabled
    @Test
    fun the_session_correlation_and_causation_ids_are_stamped_on_every_event_when_enabled(allMetadata: ComplianceEventMetadataAllFixture) {
        use(allMetadata)

        val session = openSession()
        session.correlationId = "test-correlation-id"
        session.causationId = "test-causation-id"
        val streamId = startThreeEventStream(session)

        val events = session.events.fetchStream(streamId)
        assertEquals(3, events.size)
        for (event in events) {
            assertEquals("test-correlation-id", event.correlationId())
            assertEquals("test-causation-id", event.causationId())
        }
    }

    // Marten: flexible_event_metadata.check_metadata_correlation_id_disabled, check_metadata_causation_id_disabled
    @Test
    fun the_session_correlation_and_causation_ids_are_dropped_when_disabled(noMetadata: ComplianceEventMetadataNoneFixture) {
        use(noMetadata)

        val session = openSession()
        session.correlationId = "test-correlation-id"
        session.causationId = "test-causation-id"
        val streamId = startThreeEventStream(session)

        val events = session.events.fetchStream(streamId)
        assertEquals(3, events.size)
        for (event in events) {
            assertTrue(event.correlationId().isNullOrEmpty())
            assertTrue(event.causationId().isNullOrEmpty())
        }
    }

    // Marten: flexible_event_metadata.enable_all_also_enables_the_user_name
    @Test
    fun the_session_user_name_is_stamped_on_every_event_when_enabled(allMetadata: ComplianceEventMetadataAllFixture) {
        use(allMetadata)

        val session = openSession()
        session.lastModifiedBy = "Last Person"
        val streamId = startThreeEventStream(session)

        val events = session.events.fetchStream(streamId)
        assertFalse(events.isEmpty())
        for (event in events) assertEquals("Last Person", event.userName())
    }

    @Test
    fun the_session_user_name_is_dropped_when_disabled(noMetadata: ComplianceEventMetadataNoneFixture) {
        use(noMetadata)

        val session = openSession()
        session.lastModifiedBy = "Last Person"
        val streamId = startThreeEventStream(session)

        for (event in session.events.fetchStream(streamId)) assertTrue(event.userName().isNullOrEmpty())
    }

    // Marten: flexible_event_metadata.check_user_defined_metadata_enabled, check_flexible_metadata_with_all_enabled
    @Test
    fun a_session_header_is_stamped_on_every_event_when_enabled(allMetadata: ComplianceEventMetadataAllFixture) {
        use(allMetadata)

        val session = openSession()
        session.correlationId = "test-correlation-id"
        session.causationId = "test-causation-id"
        session.setHeader("my-custom-metadata", "my-custom-metadata-value")
        val streamId = startThreeEventStream(session)

        val events = session.events.fetchStream(streamId)
        assertEquals(3, events.size)
        for (event in events) {
            assertEquals("test-correlation-id", event.correlationId())
            assertEquals("test-causation-id", event.causationId())
            assertEquals("my-custom-metadata-value", shouldNotBeNull(event.header("my-custom-metadata")).toString())
            // Marten's check_user_defined_metadata_not_exists (marten#2100): a header nobody set reads null
            assertNull(event.header("my-custom-metadata-2"))
        }
    }

    // Marten: flexible_event_metadata.check_user_defined_metadata_disabled
    @Test
    fun a_session_header_is_dropped_when_headers_are_disabled(noMetadata: ComplianceEventMetadataNoneFixture) {
        use(noMetadata)

        val session = openSession()
        session.setHeader("my-custom-metadata", "my-custom-metadata-value")
        val streamId = startThreeEventStream(session)

        for (event in session.events.fetchStream(streamId)) assertNull(event.header("my-custom-metadata"))
    }

    // Marten: flexible_event_metadata.check_writing_empty_headers_system_text_json
    @Test
    fun an_event_with_no_headers_saves_with_every_metadata_column_enabled(allMetadata: ComplianceEventMetadataAllFixture) {
        use(allMetadata)

        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, ShipmentBooked("SHP-1"))
        session.saveChanges()

        assertNull(session.events.fetchStream(streamId).single().header("anything"))
    }

    // ---- metadata set on one event (jasperfx#1472, Marten's overriding_metadata) ----

    // Marten: overriding_metadata.capture_user_name_information
    @Test
    fun a_user_name_set_on_one_event_beats_the_sessions(allMetadata: ComplianceEventMetadataAllFixture) {
        use(allMetadata)

        val session = openSession()
        session.lastModifiedBy = "Larry Bird"
        val streamId = startThreeEventStream(session) { action -> action.events()[0].userName("Kevin McHale") }

        val events = session.events.fetchStream(streamId)
        assertEquals("Kevin McHale", events[0].userName())
        assertEquals("Larry Bird", events[1].userName())
        assertEquals("Larry Bird", events[2].userName())
    }

    // Marten: overriding_metadata.override_correlation_and_causation
    @Test
    fun correlation_and_causation_set_on_one_event_beat_the_sessions(allMetadata: ComplianceEventMetadataAllFixture) {
        use(allMetadata)

        val sessionCorrelation = UUID.randomUUID().toString()
        val sessionCausation = UUID.randomUUID().toString()
        val eventCorrelation = UUID.randomUUID().toString()
        val eventCausation = UUID.randomUUID().toString()

        val session = openSession()
        session.correlationId = sessionCorrelation
        session.causationId = sessionCausation
        val streamId = startThreeEventStream(session) { action ->
            action.events()[0].correlationId(eventCorrelation)
            action.events()[0].causationId(eventCausation)
        }

        val events = session.events.fetchStream(streamId)
        assertEquals(eventCorrelation, events[0].correlationId())
        assertEquals(eventCausation, events[0].causationId())
        assertEquals(sessionCorrelation, events[1].correlationId())
        assertEquals(sessionCausation, events[1].causationId())
    }

    // Marten: overriding_metadata.override_event_id_on_start
    @Test
    fun an_event_id_set_before_the_save_is_kept() {
        val eventId = UUID.randomUUID()

        val session = openSession()
        val streamId = startThreeEventStream(session) { action -> action.events()[1].id(eventId) }

        assertEquals(eventId, session.events.fetchStream(streamId)[1].id())
    }

    // Marten: overriding_metadata.set_header_on_individual_events
    @Test
    fun each_event_keeps_its_own_value_of_a_header() {
        val session = openSession()
        val streamId = startThreeEventStream(session) { action ->
            action.events()[0].withHeader("color", "red")
            action.events()[1].withHeader("color", "blue")
            action.events()[2].withHeader("color", "green")
        }

        val events = session.events.fetchStream(streamId)
        assertEquals("red", events[0].header("color").toString())
        assertEquals("blue", events[1].header("color").toString())
        assertEquals("green", events[2].header("color").toString())
    }

    // Marten: overriding_metadata.override_header_on_event_with_as_type_then_get_header_but_declared_as_object
    @Test
    fun a_header_on_an_event_built_from_an_object_typed_body_is_kept_on_append() {
        val session = openSession()
        val streamId = startThreeEventStream(session)

        val data: Any = ShipmentBooked("SHP-3")
        val withHeader = session.events.buildEvent(data).withHeader("color", "orange")
        // C#'s IEvent<ShipmentBooked>: the wrapper holds the body as its own type
        assertTrue(withHeader.data() is ShipmentBooked)
        assertEquals(ShipmentBooked::class.java, withHeader.eventType())
        session.events.append(streamId, withHeader)
        session.saveChanges()

        val events = session.events.fetchStream(streamId)
        assertEquals(4, events.size)
        assertEquals("orange", events.last().header("color").toString())
    }

    // Marten: overriding_metadata.override_timestamp_on_start, override_timestamp_on_start_with_wrapper
    @Test
    fun a_timestamp_set_on_an_event_that_starts_a_stream_is_kept() {
        assumeTrue(supportsEventTimestampOverrides, "This event store stamps its own timestamps on appended events.")
        val timestamp = anHourBeforeToday()

        val session = openSession()
        val first = startThreeEventStream(session) { action -> action.events()[0].timestamp(timestamp) }

        val second = UUID.randomUUID()
        session.events.startStream(second, Event.of(ShipmentBooked("SHP-1")).atTimestamp(timestamp), ShipmentBooked("SHP-2"))
        session.saveChanges()

        assertEquals(timestamp, session.events.fetchStream(first)[0].timestamp())
        assertEquals(timestamp, session.events.fetchStream(second)[0].timestamp())
    }

    // Marten: overriding_metadata.override_timestamp_on_append, override_timestamp_on_append_with_wrapper
    @Test
    fun a_timestamp_set_on_an_appended_event_is_kept() {
        assumeTrue(supportsEventTimestampOverrides, "This event store stamps its own timestamps on appended events.")
        val timestamp = anHourBeforeToday()

        val session = openSession()
        val streamId = startThreeEventStream(session)

        val action = session.events.append(streamId, ShipmentBooked("SHP-3"), ShipmentBooked("SHP-4"))
        action.events()[0].timestamp(timestamp)
        session.saveChanges()

        val wrapped = Event.of(ShipmentBooked("SHP-5"))
        wrapped.timestamp(timestamp)
        session.events.append(streamId, wrapped)
        session.saveChanges()

        val events = session.events.fetchStream(streamId)
        assertEquals(timestamp, events[3].timestamp())
        assertEquals(timestamp, events[5].timestamp())
    }
}

/** The suite in the JVM's default append mode. */
class EventMetadataCompliance : EventMetadataComplianceBase<ComplianceEventMetadataFixture>(ComplianceEventMetadataFixture::class.java)

/**
 * The suite a second time under the `Quick` append mode: C#'s `quick_append_event_metadata_compliance` (the
 * `AppendModeAxis`, jasperfx#1467), each configuration in its schema with `_quick` after it.
 */
class QuickAppendEventMetadataCompliance :
    EventMetadataComplianceBase<ComplianceEventMetadataQuickFixture>(ComplianceEventMetadataQuickFixture::class.java) {
    private lateinit var all: StoreFixture
    private lateinit var none: StoreFixture

    @BeforeEach
    fun theQuickAxis(all: ComplianceEventMetadataAllQuickFixture, none: ComplianceEventMetadataNoneQuickFixture) {
        this.all = all
        this.none = none
    }

    override fun onAxis(configuration: StoreFixture): StoreFixture = when (configuration) {
        is ComplianceEventMetadataAllFixture -> all
        is ComplianceEventMetadataNoneFixture -> none
        else -> configuration
    }
}
