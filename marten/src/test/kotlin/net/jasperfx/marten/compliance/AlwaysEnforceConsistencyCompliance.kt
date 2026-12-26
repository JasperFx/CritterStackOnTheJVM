package net.jasperfx.marten.compliance

import net.jasperfx.ConcurrencyException
import net.jasperfx.marten.compliance.fixture.ComplianceEnforceConsistencyFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEnforceConsistencyStringFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

data class ManifestOpened(val destination: String)

data class ManifestItemAdded(val count: Int)

data class ManifestSealed(val note: String? = null)

class ComplianceManifest {
    var id: UUID = UUID(0L, 0L)
    var destination: String = ""
    var parcels: Int = 0
    var dispatched: Boolean = false

    fun apply(e: ManifestItemAdded) { parcels += e.count }

    fun apply(@Suppress("UNUSED_PARAMETER") e: ManifestSealed) { dispatched = true }

    companion object {
        @JvmStatic
        fun create(e: ManifestOpened): ComplianceManifest = ComplianceManifest().also { it.destination = e.destination }
    }
}

/** The string-keyed twin: stream identity is the store's setting, so the string half has a store and a type of its own. */
class ComplianceManifestByKey {
    var id: String = ""
    var destination: String = ""
    var parcels: Int = 0

    fun apply(e: ManifestItemAdded) { parcels += e.count }

    companion object {
        @JvmStatic
        fun create(e: ManifestOpened): ComplianceManifestByKey = ComplianceManifestByKey().also { it.destination = e.destination }
    }
}

/**
 * `EventStream.alwaysEnforceConsistency`, the version of a stream checked by a save that appends nothing to it:
 * JasperFx.Events.ComplianceTests' `Suites/AlwaysEnforceConsistencyCompliance.cs` at JasperFx 3.35.0, on inline
 * snapshots. The failure is asserted as the shared [ConcurrencyException], as in C#.
 */
class AlwaysEnforceConsistencyCompliance :
    EventStoreComplianceSuite<ComplianceEnforceConsistencyFixture>(ComplianceEnforceConsistencyFixture::class.java) {

    private fun aManifest(vararg extra: Any): UUID {
        val streamId = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(ComplianceManifest::class.java, streamId, listOf<Any>(ManifestOpened("Bree")) + extra)
            session.saveChanges()
        }
        return streamId
    }

    private fun aManifestByKey(vararg extra: Any): String {
        val key = "shipment/" + UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(ComplianceManifestByKey::class.java, key, listOf<Any>(ManifestOpened("Bree")) + extra)
            session.saveChanges()
        }
        return key
    }

    /** An append by another session, which makes the version the fact fetched stale. */
    private fun sneakInAnEvent(streamId: UUID) = openSession().use { other ->
        other.events.append(streamId, ManifestItemAdded(1))
        other.saveChanges()
    }

    private fun sneakInAnEvent(streamKey: String) = openSession().use { other ->
        other.events.append(streamKey, ManifestItemAdded(1))
        other.saveChanges()
    }

    @Test
    fun the_default_is_off() {
        val streamId = aManifest()

        val stream = openSession().events.fetchForWriting(ComplianceManifest::class.java, streamId)
        assertFalse(stream.alwaysEnforceConsistency())
    }

    @Test
    fun the_default_is_off_for_string_identity(configuration: ComplianceEnforceConsistencyStringFixture) {
        use(configuration)
        val key = aManifestByKey()

        val stream = openSession().events.fetchForWriting(ComplianceManifestByKey::class.java, key)
        assertFalse(stream.alwaysEnforceConsistency())
    }

    @Test
    fun with_the_flag_off_an_empty_unit_of_work_does_not_check_the_version() {
        val streamId = aManifest(ManifestItemAdded(2))

        val session = openSession()
        val stream = session.events.fetchForWriting(ComplianceManifest::class.java, streamId)
        assertFalse(stream.alwaysEnforceConsistency())

        sneakInAnEvent(streamId)

        // No events appended, flag off: nothing to check, nothing to throw.
        session.saveChanges()
    }

    @Test
    fun with_the_flag_on_and_no_drift_an_empty_unit_of_work_still_commits() {
        val streamId = aManifest(ManifestItemAdded(2), ManifestSealed())

        val session = openSession()
        val stream = session.events.fetchForWriting(ComplianceManifest::class.java, streamId)
        stream.alwaysEnforceConsistency(true)

        // Nobody moved the stream, so the assertion holds and the commit succeeds.
        session.saveChanges()

        assertEquals(3L, shouldNotBeNull(session.events.fetchStreamState(streamId)).version())
    }

    @Test
    fun with_the_flag_on_an_empty_unit_of_work_fails_on_version_drift() {
        val streamId = aManifest(ManifestItemAdded(2))

        assertThrows(ConcurrencyException::class.java) {
            openSession().use { session ->
                val stream = session.events.fetchForWriting(ComplianceManifest::class.java, streamId)
                stream.alwaysEnforceConsistency(true)

                sneakInAnEvent(streamId)

                session.saveChanges()
            }
        }
    }

    @Test
    fun with_the_flag_on_and_events_present_the_write_still_lands() {
        val streamId = aManifest(ManifestItemAdded(2))

        openSession().use { session ->
            val stream = session.events.fetchForWriting(ComplianceManifest::class.java, streamId)
            stream.alwaysEnforceConsistency(true)
            stream.appendOne(ManifestItemAdded(3))
            session.saveChanges()
        }

        val shipment = shouldNotBeNull(openSession().load(ComplianceManifest::class.java, streamId))
        assertEquals(5, shipment.parcels)
    }

    @Test
    fun with_the_flag_on_and_events_present_the_version_is_still_checked() {
        val streamId = aManifest(ManifestItemAdded(2))

        assertThrows(ConcurrencyException::class.java) {
            openSession().use { session ->
                val stream = session.events.fetchForWriting(ComplianceManifest::class.java, streamId)
                stream.alwaysEnforceConsistency(true)
                stream.appendOne(ManifestItemAdded(3))

                sneakInAnEvent(streamId)

                session.saveChanges()
            }
        }
    }

    @Test
    fun with_the_flag_on_a_never_created_stream_commits() {
        val session = openSession()
        val stream = session.events.fetchForWriting(ComplianceManifest::class.java, UUID.randomUUID())

        assertNull(stream.aggregate())
        stream.alwaysEnforceConsistency(true)

        session.saveChanges()
    }

    @Test
    fun with_the_flag_on_and_no_drift_a_string_identified_stream_commits(configuration: ComplianceEnforceConsistencyStringFixture) {
        use(configuration)
        val key = aManifestByKey(ManifestItemAdded(2))

        val session = openSession()
        val stream = session.events.fetchForWriting(ComplianceManifestByKey::class.java, key)
        stream.alwaysEnforceConsistency(true)

        session.saveChanges()
    }

    @Test
    fun with_the_flag_on_a_string_identified_stream_fails_on_version_drift(configuration: ComplianceEnforceConsistencyStringFixture) {
        use(configuration)
        val key = aManifestByKey(ManifestItemAdded(2))

        assertThrows(ConcurrencyException::class.java) {
            openSession().use { session ->
                val stream = session.events.fetchForWriting(ComplianceManifestByKey::class.java, key)
                stream.alwaysEnforceConsistency(true)

                sneakInAnEvent(key)

                session.saveChanges()
            }
        }
    }

    @Test
    fun the_flag_is_scoped_to_the_stream_that_set_it() {
        val enforced = aManifest(ManifestItemAdded(2))
        val relaxed = aManifest(ManifestItemAdded(2))

        val session = openSession()

        val relaxedStream = session.events.fetchForWriting(ComplianceManifest::class.java, relaxed)
        val enforcedStream = session.events.fetchForWriting(ComplianceManifest::class.java, enforced)
        enforcedStream.alwaysEnforceConsistency(true)

        // Drift on the stream that did NOT opt in.
        sneakInAnEvent(relaxed)

        assertFalse(relaxedStream.alwaysEnforceConsistency())
        session.saveChanges()
    }
}
