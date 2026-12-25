package net.jasperfx.marten.compliance

import net.jasperfx.events.EmptyEventStreamException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.marten.compliance.fixture.ComplianceGuidFixture
import net.jasperfx.marten.compliance.fixture.ComplianceStringFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

// ---- Event append events ----

data class AppendLedgerOpened(val owner: String)

data class AppendLedgerCredited(val amount: BigDecimal)

data class AppendLedgerNoted(val note: String)

/**
 * The aggregate type the typed `startStream` calls of [EventAppendCompliance] name. Never registered or folded.
 */
class AppendLedger {
    var id: UUID = UUID(0L, 0L)
}

/**
 * The stream start and append contract (jasperfx#1472): what `startStream` and `append` refuse. JasperFx.Events
 * ComplianceTests' `Suites/EventAppendCompliance.cs` at JasperFx 3.35.0.
 *
 * Ported from Marten's `start_stream_should_enforce_that_it_is_a_new_stream` and
 * `cannot_start_a_stream_with_zero_events`, among others. `EmptyEventStreamException` is asserted by its type,
 * because the refusal is thrown before anything reaches the store.
 *
 * The C# configurations name the schemas `compliance_event_append` and `compliance_event_append_string` and register
 * the event types, so the facts run on the default store of their stream identity. The facts on the expected-version
 * and exclusive appends, on several streams in one unit of work and on conjoined tenancy wait for their nodes.
 */
class EventAppendCompliance : EventStoreComplianceSuite<ComplianceGuidFixture>(ComplianceGuidFixture::class.java) {
    private fun newKey(): String = "ledger-" + UUID.randomUUID().toString().replace("-", "")

    // ---- startStream ----

    // Marten: start_stream_should_enforce_that_it_is_a_new_stream.throw_exception_if_start_stream_is_called_on_existing_stream
    @Test
    fun starting_a_stream_that_already_exists_is_refused() {
        val streamId = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(streamId, AppendLedgerOpened("Ada"))
            session.saveChanges()
        }

        openSession().use { session ->
            session.events.startStream(streamId, AppendLedgerOpened("Grace"))
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }

        // The refused start wrote nothing over the stream that was there.
        val query = openSession()
        val events = query.events.fetchStream(streamId)
        assertEquals(1, events.size)
        assertEquals(AppendLedgerOpened("Ada"), events[0].data())
    }

    // Marten: cannot_start_a_stream_with_zero_events.cannot_start_the_same_stream_twice_with_the_same_session
    @Test
    fun starting_the_same_stream_again_on_the_session_that_started_it_is_refused(stringConfiguration: ComplianceStringFixture) {
        use(stringConfiguration)
        val key = newKey()

        val session = openSession()
        session.events.startStream(key, AppendLedgerOpened("Ada"))
        session.saveChanges()

        session.events.startStream(key, AppendLedgerOpened("Ada"))
        assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
    }

    // Marten: cannot_start_a_stream_with_zero_events.should_be_unable_to_start_a_stream_without_any_events_as_guid
    @Test
    fun a_stream_cannot_be_started_without_events() {
        val session = openSession()

        assertThrows(EmptyEventStreamException::class.java) { session.events.startStream(UUID.randomUUID()) }
        assertThrows(EmptyEventStreamException::class.java) { session.events.startStream(AppendLedger::class.java, UUID.randomUUID()) }
    }

    // Marten: cannot_start_a_stream_with_zero_events.should_be_unable_to_start_a_stream_without_any_events_as_string
    @Test
    fun a_string_keyed_stream_cannot_be_started_without_events(stringConfiguration: ComplianceStringFixture) {
        use(stringConfiguration)

        val session = openSession()

        assertThrows(EmptyEventStreamException::class.java) { session.events.startStream(newKey()) }
        assertThrows(EmptyEventStreamException::class.java) { session.events.startStream(AppendLedger::class.java, newKey()) }
    }
}
