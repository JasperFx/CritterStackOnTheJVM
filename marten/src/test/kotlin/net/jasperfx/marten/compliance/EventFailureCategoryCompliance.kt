package net.jasperfx.marten.compliance

import net.jasperfx.events.EventDeserializationFailureException
import net.jasperfx.events.NonExistentStreamException
import net.jasperfx.events.UnknownEventTypeException
import net.jasperfx.events.StreamLockedException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.compliance.fixture.ComplianceFailuresFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID

/**
 * The event store's failure categories, each asserted by its exception: JasperFx.Events.ComplianceTests'
 * `Suites/EventFailureCategoryCompliance.cs` at JasperFx 3.35.0. The C# asserts a category
 * (`ComplianceExceptionKind`) that each store maps to its own type; the JVM has one type per category, in
 * `net.jasperfx.events`.
 *
 * The non-existent stream facts run on every store; the locked-stream facts need a lock a second session can run
 * into, which this store takes (`SupportsStreamLocking`). The two facts on reading an event that cannot be read
 * change the row underneath the store, as the C# fixture does (`SupportsUnknownEventTypes`,
 * `SupportsUnreadableEvents`).
 */
class EventFailureCategoryCompliance : EventStoreComplianceSuite<ComplianceFailuresFixture>(ComplianceFailuresFixture::class.java) {
    private fun anAccount(): UUID {
        val id = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(ComplianceAccount::class.java, id, AccountOpened("Ishmael"), MoneyDeposited(BigDecimal(10)))
            session.saveChanges()
        }
        return id
    }

    private fun lastSequenceOf(id: UUID): Long = openSession().use { session -> session.events.fetchStream(id).last().sequence() }

    @Test
    fun reading_a_stream_with_an_event_of_an_unknown_type_fails_as_an_unknown_event_type() {
        val id = anAccount()
        fixture.makeEventTypeUnknown(lastSequenceOf(id))

        val session = openSession()
        assertThrows(UnknownEventTypeException::class.java) { session.events.fetchStream(id) }
    }

    @Test
    fun reading_a_stream_with_an_unreadable_event_fails_as_a_deserialization_failure() {
        val id = anAccount()
        fixture.makeEventUnreadable(lastSequenceOf(id))

        val session = openSession()
        assertThrows(EventDeserializationFailureException::class.java) { session.events.fetchStream(id) }
    }

    /** The fixture's `OpenSessionThatGivesUpOnLocksQuickly`: Marten's is a session with a one-second timeout. */
    private fun openSessionThatGivesUpOnLocksQuickly(): DocumentSession =
        resources.add(store.lightweightSession(SessionOptions.builder().timeout(Duration.ofSeconds(1)).build()))

    @Test
    fun append_optimistic_to_a_stream_that_does_not_exist_fails_as_a_non_existent_stream() {
        val session = openSession()

        assertThrows(NonExistentStreamException::class.java) {
            session.events.appendOptimistic(UUID.randomUUID(), MoneyDeposited(BigDecimal(1)))
            session.saveChanges()
        }
    }

    @Test
    fun append_exclusive_to_a_stream_that_does_not_exist_fails_as_a_non_existent_stream() {
        val session = openSession()

        assertThrows(NonExistentStreamException::class.java) {
            session.events.appendExclusive(UUID.randomUUID(), MoneyDeposited(BigDecimal(1)))
            session.saveChanges()
        }
    }

    @Test
    fun append_exclusive_to_a_stream_another_session_holds_fails_as_stream_locked() {
        val id = anAccount()

        val holder = openSession()
        holder.events.appendExclusive(id, MoneyDeposited(BigDecimal(5)))

        val other = openSessionThatGivesUpOnLocksQuickly()
        assertThrows(StreamLockedException::class.java) {
            other.events.appendExclusive(id, MoneyWithdrawn(BigDecimal(1)))
            other.saveChanges()
        }
    }

    @Test
    fun an_exclusive_fetch_of_a_stream_another_session_holds_fails_as_stream_locked() {
        val id = anAccount()

        val holder = openSession()
        val held = holder.events.fetchForExclusiveWriting(ComplianceAccount::class.java, id)
        assertEquals(0, BigDecimal(10).compareTo(shouldNotBeNull(held.aggregate()).balance))

        val other = openSessionThatGivesUpOnLocksQuickly()
        assertThrows(StreamLockedException::class.java) { other.events.fetchForExclusiveWriting(ComplianceAccount::class.java, id) }
    }
}
