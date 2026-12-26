package net.jasperfx.marten.compliance

import net.jasperfx.ConcurrencyException
import net.jasperfx.events.EmptyEventStreamException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.NonExistentStreamException
import net.jasperfx.marten.compliance.fixture.ComplianceEventAppendConjoinedFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventAppendConjoinedQuickFixture
import net.jasperfx.marten.compliance.fixture.ComplianceGuidFixture
import net.jasperfx.marten.compliance.fixture.ComplianceGuidQuickFixture
import net.jasperfx.marten.compliance.fixture.ComplianceStringFixture
import net.jasperfx.marten.compliance.fixture.ComplianceStringQuickFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.BeforeEach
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
 * the event types, so the facts run on the default store of their stream identity. The fact on conjoined tenancy has the
 * store of its own configuration ([ComplianceEventAppendConjoinedFixture]).
 */
abstract class EventAppendComplianceBase<F : StoreFixture>(fixtureType: Class<F>) : EventStoreComplianceSuite<F>(fixtureType) {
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

    // Marten: start_stream_should_enforce_that_it_is_a_new_stream
    //   .does_not_throw_exception_if_start_stream_is_called_on_existing_stream_with_the_same_tenant_and_tenancy_style_conjoined
    // (which, despite its name, asserts the collision)
    @Test
    fun under_conjoined_tenancy_starting_an_existing_stream_in_its_own_tenant_is_refused(conjoinedConfiguration: ComplianceEventAppendConjoinedFixture) {
        use(conjoinedConfiguration)
        val streamId = UUID.randomUUID()

        resources.add(store.lightweightSession("acme")).use { session ->
            session.events.startStream(streamId, AppendLedgerOpened("Ada"))
            session.saveChanges()
        }

        resources.add(store.lightweightSession("acme")).use { session ->
            session.events.startStream(streamId, AppendLedgerOpened("Ada"))
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }
    }

    // ---- appendOptimistic / appendExclusive against a stream that does not exist ----

    // The Guid-keyed pair is pinned by EventFailureCategoryCompliance; only the string-keyed pair is new here.

    // Marten: append_events_optimistic_or_exclusive_with_string_identity
    //   .append_optimistic_sad_path_because_the_stream_does_not_already_exist
    @Test
    fun appending_optimistically_to_a_string_key_that_does_not_exist_is_refused(stringConfiguration: ComplianceStringFixture) {
        use(stringConfiguration)

        val session = openSession()

        assertThrows(NonExistentStreamException::class.java) { session.events.appendOptimistic(newKey(), AppendLedgerCredited(BigDecimal(10))) }
    }

    // Marten: append_events_optimistic_or_exclusive_with_string_identity
    //   .append_exclusive_sad_path_because_the_stream_does_not_already_exist
    @Test
    fun appending_exclusively_to_a_string_key_that_does_not_exist_is_refused(stringConfiguration: ComplianceStringFixture) {
        use(stringConfiguration)

        val session = openSession()

        assertThrows(NonExistentStreamException::class.java) { session.events.appendExclusive(newKey(), AppendLedgerCredited(BigDecimal(10))) }
    }

    // ---- appendOptimistic losing a race ----

    // Marten: append_events_optimistic_or_exclusive_with_guid_identity.append_optimistic_sad_path_with_concurrency_issue
    @Test
    fun an_optimistic_append_fails_when_another_write_commits_first() {
        val streamId = UUID.randomUUID()

        val first = openSession()
        first.events.startStream(streamId, AppendLedgerOpened("Ada"), AppendLedgerCredited(BigDecimal(10)))
        first.saveChanges()

        // Reads the stream's version now, and checks it at commit
        first.events.appendOptimistic(streamId, AppendLedgerCredited(BigDecimal(20)))

        openSession().use { second ->
            second.events.append(streamId, AppendLedgerNoted("in between"))
            second.saveChanges()
        }

        assertThrows(ConcurrencyException::class.java) { first.saveChanges() }

        val query = openSession()
        assertEquals(3L, shouldNotBeNull(query.events.fetchStreamState(streamId)).version())
    }

    // Marten: append_events_optimistic_or_exclusive_with_string_identity.append_optimistic_sad_path_with_concurrency_issue
    @Test
    fun an_optimistic_append_to_a_string_key_fails_when_another_write_commits_first(stringConfiguration: ComplianceStringFixture) {
        use(stringConfiguration)

        val key = newKey()

        val first = openSession()
        first.events.startStream(key, AppendLedgerOpened("Ada"), AppendLedgerCredited(BigDecimal(10)))
        first.saveChanges()

        first.events.appendOptimistic(key, AppendLedgerCredited(BigDecimal(20)))

        openSession().use { second ->
            second.events.append(key, AppendLedgerNoted("in between"))
            second.saveChanges()
        }

        assertThrows(ConcurrencyException::class.java) { first.saveChanges() }

        val query = openSession()
        assertEquals(3L, shouldNotBeNull(query.events.fetchStreamState(key)).version())
    }

    // ---- Several streams in one unit of work ----

    // Marten: event_store_with_string_identifiers_for_stream.store_on_multiple_streams_at_a_time
    @Test
    fun several_string_keyed_streams_commit_in_one_unit_of_work(stringConfiguration: ComplianceStringFixture) {
        use(stringConfiguration)

        val first = newKey()
        val second = newKey()

        openSession().use { session ->
            session.events.append(first, AppendLedgerNoted("a"), AppendLedgerNoted("b"))
            session.events.append(second, AppendLedgerNoted("c"), AppendLedgerNoted("d"), AppendLedgerNoted("e"))
            session.saveChanges()
        }

        val query = openSession()

        val firstState = shouldNotBeNull(query.events.fetchStreamState(first))
        assertEquals(first, firstState.key())
        assertEquals(2L, firstState.version())

        val secondState = shouldNotBeNull(query.events.fetchStreamState(second))
        assertEquals(second, secondState.key())
        assertEquals(3L, secondState.version())
    }

    // The Guid twin of store_on_multiple_streams_at_a_time, mixing a started stream with appends to an existing one
    @Test
    fun several_streams_commit_in_one_unit_of_work() {
        val existing = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(existing, AppendLedgerOpened("Ada"))
            session.saveChanges()
        }

        val started = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(started, AppendLedgerOpened("Grace"), AppendLedgerCredited(BigDecimal(5)))
            session.events.append(existing, AppendLedgerCredited(BigDecimal(10)), AppendLedgerCredited(BigDecimal(20)))
            session.saveChanges()
        }

        val query = openSession()
        assertEquals(2L, shouldNotBeNull(query.events.fetchStreamState(started)).version())
        assertEquals(3L, shouldNotBeNull(query.events.fetchStreamState(existing)).version())

        val events = query.events.fetchStream(existing)
        assertEquals(listOf(1L, 2L, 3L), events.map { it.version() })
    }
}

/** The suite on the default stores of both stream identities, in the JVM's default append mode. */
class EventAppendCompliance : EventAppendComplianceBase<ComplianceGuidFixture>(ComplianceGuidFixture::class.java)

/**
 * The suite a second time under the `Quick` append mode: C#'s `quick_append_event_append_compliance` (the
 * `AppendModeAxis`, jasperfx#1467), in `compliance_guid_quick` and `compliance_string_quick`.
 */
class QuickAppendEventAppendCompliance : EventAppendComplianceBase<ComplianceGuidQuickFixture>(ComplianceGuidQuickFixture::class.java) {
    private lateinit var stringKeyed: StoreFixture
    private lateinit var conjoined: StoreFixture

    @BeforeEach
    fun theQuickAxis(stringKeyed: ComplianceStringQuickFixture, conjoined: ComplianceEventAppendConjoinedQuickFixture) {
        this.stringKeyed = stringKeyed
        this.conjoined = conjoined
    }

    override fun onAxis(configuration: StoreFixture): StoreFixture = when (configuration) {
        is ComplianceStringFixture -> stringKeyed
        is ComplianceEventAppendConjoinedFixture -> conjoined
        else -> configuration
    }
}
