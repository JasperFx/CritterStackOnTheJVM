package net.jasperfx.marten.compliance

import net.jasperfx.events.StreamActionType
import net.jasperfx.marten.compliance.fixture.CompliancePendingStreamsFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceWidget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

data class KilnFired(val site: String = "")
data class KilnCooled(val degrees: Int = 0)

/** The stream marker of the kiln facts: C#'s `ComplianceKiln`. */
class ComplianceKiln {
    var id: String = ""
}

/**
 * The stream actions a session has queued and not yet committed (`session.pendingChanges.streams()`, C#'s
 * `IDocumentSessionOperations.PendingStreams`, jasperfx#673): JasperFx.Events.ComplianceTests'
 * `Suites/PendingStreamActionsCompliance.cs` at JasperFx 3.35.0.
 *
 * Every fact reads the collection through the session, never through the value `startStream` or `append` returned:
 * the accessor is for code that did not do the appending (a listener, a pre-commit hook).
 *
 * `enlisting_documents_alone_does_not_produce_a_pending_stream` is the document node's.
 */
class PendingStreamActionsCompliance :
    DocumentStorageComplianceSuite<CompliancePendingStreamsFixture>(CompliancePendingStreamsFixture::class.java) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllEventData()
        super.beforeTest()
    }

    private fun aKey(): String = UUID.randomUUID().toString()

    @Test
    fun a_session_with_nothing_enlisted_has_no_pending_streams() {
        val session = lightweightSession()

        assertTrue(session.pendingChanges.streams().isEmpty())
    }

    @Test
    fun a_started_stream_is_pending_before_the_commit() {
        val streamKey = aKey()
        val session = lightweightSession()

        session.events.startStream(ComplianceKiln::class.java, streamKey, KilnFired("North Ridge"))

        val action = session.pendingChanges.streams().single()
        assertEquals(streamKey, action.key())
        assertEquals(listOf<Any?>(KilnFired("North Ridge")), action.events().map { it.data() })
    }

    @Test
    fun pending_streams_carry_every_event_enlisted_for_a_stream_in_order() {
        val streamKey = aKey()
        val session = lightweightSession()

        session.events.startStream(ComplianceKiln::class.java, streamKey, KilnFired("South Ridge"))
        session.events.append(streamKey, KilnCooled(120))

        val action = session.pendingChanges.streams().single()
        assertEquals(streamKey, action.key())
        assertEquals(listOf<Class<*>>(KilnFired::class.java, KilnCooled::class.java), action.events().map { it.data()!!.javaClass })
    }

    @Test
    fun several_streams_are_all_pending_together() {
        val first = aKey()
        val second = aKey()
        val session = lightweightSession()

        session.events.startStream(ComplianceKiln::class.java, first, KilnFired("East Ridge"))
        session.events.startStream(ComplianceKiln::class.java, second, KilnFired("West Ridge"))

        assertEquals(listOf(first, second).sorted(), session.pendingChanges.streams().map { it.key() }.sortedBy { it })
    }

    @Test
    fun appending_to_an_existing_stream_is_pending_too() {
        val streamKey = aKey()
        store.lightweightSession().use { setup ->
            setup.events.startStream(ComplianceKiln::class.java, streamKey, KilnFired("Old Kiln"))
            setup.saveChanges()
        }
        val session = lightweightSession()

        session.events.append(streamKey, KilnCooled(90))

        val action = session.pendingChanges.streams().single()
        assertEquals(streamKey, action.key())
        assertEquals(listOf<Any?>(KilnCooled(90)), action.events().map { it.data() })
    }

    @Test
    fun committing_clears_the_pending_streams() {
        val session = lightweightSession()

        session.events.startStream(ComplianceKiln::class.java, aKey(), KilnFired("Kiln Two"))
        assertFalse(session.pendingChanges.streams().isEmpty())

        session.saveChanges()

        // a session is used again after a commit: a collection that still held the committed actions would count them twice
        assertTrue(session.pendingChanges.streams().isEmpty())
    }

    @Test
    fun pending_streams_are_reported_per_session() {
        val mine = aKey()
        val theirs = aKey()
        val one = lightweightSession()
        val two = lightweightSession()

        one.events.startStream(ComplianceKiln::class.java, mine, KilnFired("Mine"))
        two.events.startStream(ComplianceKiln::class.java, theirs, KilnFired("Theirs"))

        assertEquals(mine, one.pendingChanges.streams().single().key())
        assertEquals(theirs, two.pendingChanges.streams().single().key())
    }

    @Test
    fun a_pending_stream_reports_whether_it_starts_a_stream_or_appends() {
        val existing = aKey()
        val fresh = aKey()
        store.lightweightSession().use { setup ->
            setup.events.startStream(ComplianceKiln::class.java, existing, KilnFired("Existing"))
            setup.saveChanges()
        }
        val session = lightweightSession()

        session.events.startStream(ComplianceKiln::class.java, fresh, KilnFired("Fresh"))
        session.events.append(existing, KilnCooled(60))

        val byKey = session.pendingChanges.streams().associateBy { it.key() }
        assertEquals(StreamActionType.START, byKey.getValue(fresh).actionType())
        assertEquals(StreamActionType.APPEND, byKey.getValue(existing).actionType())
    }
}
