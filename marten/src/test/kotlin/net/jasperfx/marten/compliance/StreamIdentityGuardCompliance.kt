package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceStreamIdentityGuardFixture
import net.jasperfx.marten.compliance.fixture.ComplianceStreamIdentityGuardStringFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class GuardLetterA
class GuardLetterB
class GuardLetterC

/** A Guid-keyed aggregate with no projection registered, so its reads take the live plan. */
class GuardLetters {
    var id: UUID? = null
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: GuardLetterA) { count++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: GuardLetterB) { count++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: GuardLetterC) { count++ }
}

/** The string-keyed twin of [GuardLetters]. */
class GuardKeyedLetters {
    var id: String = ""
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: GuardLetterA) { count++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: GuardLetterB) { count++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: GuardLetterC) { count++ }
}

/**
 * An empty stream identity (the empty `UUID`, or an empty stream key) names no stream and is never a wildcard:
 * JasperFx.Events.ComplianceTests' `Suites/StreamIdentityGuardCompliance.cs` at JasperFx 3.35.0 (jasperfx#1472),
 * ported from Marten's `empty_stream_identity_is_not_a_wildcard` (marten#6283).
 *
 * C#'s refusal is `ArgumentOutOfRangeException`; the JVM's is `IllegalArgumentException`. The C# theories over a
 * key have two rows, the empty key and null. A Kotlin caller cannot pass null and a Java caller gets the
 * language's `NullPointerException` at the call, so the JVM's one row is the empty key.
 *
 * The facts on compacting belong to the node that builds it (the ledger names each).
 */
class StreamIdentityGuardCompliance :
    EventStoreComplianceSuite<ComplianceStreamIdentityGuardFixture>(ComplianceStreamIdentityGuardFixture::class.java) {
    private val first = UUID.randomUUID()
    private val second = UUID.randomUUID()
    private val firstKey = "first-" + UUID.randomUUID().toString().replace("-", "")
    private val secondKey = "second-" + UUID.randomUUID().toString().replace("-", "")
    private val emptyGuid = UUID(0L, 0L)

    private fun seedTwoStreams() {
        openSession().use { session ->
            session.events.startStream(GuardLetters::class.java, first, GuardLetterA(), GuardLetterB(), GuardLetterA())
            session.events.startStream(GuardLetters::class.java, second, GuardLetterA(), GuardLetterC())
            session.saveChanges()
        }
    }

    private fun useStringIdentityAndSeed(stringConfiguration: ComplianceStreamIdentityGuardStringFixture) {
        use(stringConfiguration)
        openSession().use { session ->
            session.events.startStream(GuardKeyedLetters::class.java, firstKey, GuardLetterA(), GuardLetterB(), GuardLetterA())
            session.events.startStream(GuardKeyedLetters::class.java, secondKey, GuardLetterA(), GuardLetterC())
            session.saveChanges()
        }
    }

    // Marten: empty_stream_identity_is_not_a_wildcard.fetching_the_empty_guid_reads_nothing_when_there_is_no_such_stream
    @Test
    fun fetching_the_empty_guid_reads_nothing() {
        seedTwoStreams()

        val query = openSession()
        assertTrue(query.events.fetchStream(emptyGuid).isEmpty())
    }

    // Marten: empty_stream_identity_is_not_a_wildcard.aggregating_the_empty_guid_does_not_fold_the_whole_store
    @Test
    fun aggregating_the_empty_guid_does_not_fold_the_whole_store() {
        seedTwoStreams()

        val query = openSession()
        assertNull(query.events.aggregateStream(GuardLetters::class.java, emptyGuid))
        assertEquals(3, query.events.aggregateStream(GuardLetters::class.java, first)!!.count)
    }

    // Marten: the remark on empty_stream_identity_is_not_a_wildcard, "Marten refuses both values on Append and
    // StartStream"
    @Test
    fun the_empty_guid_cannot_be_started_or_appended_to() {
        val session = openSession()

        assertThrows(IllegalArgumentException::class.java) { session.events.startStream(emptyGuid, GuardLetterA()) }
        assertThrows(IllegalArgumentException::class.java) { session.events.startStream(GuardLetters::class.java, emptyGuid, GuardLetterA()) }
        assertThrows(IllegalArgumentException::class.java) { session.events.append(emptyGuid, GuardLetterA()) }
        assertTrue(session.pendingChanges.streams().isEmpty())
    }

    // Marten: empty_stream_identity_is_not_a_wildcard.fetching_an_empty_or_null_key_reads_nothing
    @Test
    fun fetching_an_empty_or_null_key_reads_nothing(stringConfiguration: ComplianceStreamIdentityGuardStringFixture) {
        val streamKey = ""
        useStringIdentityAndSeed(stringConfiguration)

        val query = openSession()
        assertTrue(query.events.fetchStream(streamKey).isEmpty())
        assertEquals(3, query.events.fetchStream(firstKey).size)
    }

    // Marten: empty_stream_identity_is_not_a_wildcard.aggregating_an_empty_or_null_key_does_not_fold_the_whole_store
    @Test
    fun aggregating_an_empty_or_null_key_does_not_fold_the_whole_store(stringConfiguration: ComplianceStreamIdentityGuardStringFixture) {
        val streamKey = ""
        useStringIdentityAndSeed(stringConfiguration)

        val query = openSession()
        assertNull(query.events.aggregateStream(GuardKeyedLetters::class.java, streamKey))
        assertEquals(3, query.events.aggregateStream(GuardKeyedLetters::class.java, firstKey)!!.count)
    }

    // The string twin of the_empty_guid_cannot_be_started_or_appended_to
    @Test
    fun an_empty_or_null_key_cannot_be_started_or_appended_to(stringConfiguration: ComplianceStreamIdentityGuardStringFixture) {
        val streamKey = ""
        use(stringConfiguration)
        val session = openSession()

        assertThrows(IllegalArgumentException::class.java) { session.events.startStream(streamKey, GuardLetterA()) }
        assertThrows(IllegalArgumentException::class.java) { session.events.append(streamKey, GuardLetterA()) }
        assertTrue(session.pendingChanges.streams().isEmpty())
    }

    // Marten: empty_stream_identity_is_not_a_wildcard.fetching_the_latest_of_the_empty_guid_does_not_fold_the_whole_store
    @Test
    fun fetching_the_latest_of_the_empty_guid_does_not_fold_the_whole_store() {
        seedTwoStreams()

        val session = openSession()
        assertNull(session.events.fetchLatest(GuardLetters::class.java, emptyGuid))
    }

    // Marten: empty_stream_identity_is_not_a_wildcard.fetching_the_latest_of_an_empty_or_null_key_does_not_fold_the_whole_store
    @Test
    fun fetching_the_latest_of_an_empty_or_null_key_does_not_fold_the_whole_store(stringConfiguration: ComplianceStreamIdentityGuardStringFixture) {
        val streamKey = ""
        useStringIdentityAndSeed(stringConfiguration)

        val session = openSession()
        assertNull(session.events.fetchLatest(GuardKeyedLetters::class.java, streamKey))
    }

    @Test
    fun fetching_an_empty_or_null_key_for_writing_is_refused(stringConfiguration: ComplianceStreamIdentityGuardStringFixture) {
        val streamKey = ""
        useStringIdentityAndSeed(stringConfiguration)

        val session = openSession()
        assertThrows(IllegalArgumentException::class.java) { session.events.fetchForWriting(GuardKeyedLetters::class.java, streamKey) }
    }
}
