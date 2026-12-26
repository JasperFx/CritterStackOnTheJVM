package net.jasperfx.marten.compliance

import net.jasperfx.ConcurrencyException
import net.jasperfx.marten.compliance.fixture.ComplianceStringStreamsFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.aggregateStream
import net.jasperfx.marten.events.fetchForExclusiveWriting
import net.jasperfx.marten.events.fetchForWriting
import net.jasperfx.marten.events.fetchLatest
import net.jasperfx.marten.events.fetchManyForWriting
import net.jasperfx.marten.events.writeToAggregate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

// ---- String-keyed stream events and aggregate ----

data class StringLedgerOpened(val owner: String)

data class StringLedgerEntryPosted(val amount: BigDecimal)

data class StringLedgerAudited(val auditor: String)

/**
 * A plain self-aggregating type keyed by the stream's string key. The subject of this suite is the stream identity,
 * not the aggregation conventions, so the folding is as dull as possible.
 */
class StringLedger {
    var id: String = ""
    var owner: String = ""
    var balance: BigDecimal = BigDecimal.ZERO
    var entryCount: Int = 0

    fun apply(e: StringLedgerEntryPosted) {
        balance += e.amount
        entryCount++
    }

    companion object {
        @JvmStatic
        fun create(e: StringLedgerOpened): StringLedger = StringLedger().also { it.owner = e.owner }
    }
}

/**
 * The event store operations against streams named by a string, the string-keyed counterpart of the Guid-only read,
 * fetch-for-writing and archiving suites: JasperFx.Events.ComplianceTests' `Suites/StringStreamIdentityCompliance.cs`
 * at JasperFx 3.35.0.
 *
 * Stream identity is a store-level setting, so string-keyed behaviour needs its own store, and therefore its own
 * suite. This is the seam where a store is most likely to have implemented one identity well and the other by
 * analogy. No capability gates: a store that declares string identity owes the same contract on the same methods as
 * it does for Guids; the only thing that changes is which column carries the identity.
 *
 * The fact on archiving waits for its node.
 */
class StringStreamIdentityCompliance : EventStoreComplianceSuite<ComplianceStringStreamsFixture>(ComplianceStringStreamsFixture::class.java) {
    /**
     * Keys deliberately carry a slash and a dash. Both are legal in a stream key and neither is special to a store,
     * but an implementation that ever interpolates a key into SQL rather than parameterizing it tends to fall over
     * on punctuation first.
     */
    private fun streamKey(): String = "ledger/" + UUID.randomUUID().toString().replace("-", "") + "-01"

    private fun aLedger(vararg events: Any): String {
        val key = streamKey()

        openSession().use { session ->
            val all = ArrayList<Any>()
            all.add(StringLedgerOpened("Hilda"))
            all.addAll(events)
            session.events.startStream(StringLedger::class.java, key, all)
            session.saveChanges()
        }

        return key
    }

    @Test
    fun start_stream_and_read_it_back_by_key() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(25)), StringLedgerEntryPosted(BigDecimal(75)))

        val query = openSession()
        val events = query.events.fetchStream(key)

        assertEquals(3, events.size)
        assertEquals(listOf(1L, 2L, 3L), events.map { it.version() })
        assertEquals(StringLedgerOpened::class.java, events[0].data()!!.javaClass)
    }

    @Test
    fun appending_to_an_existing_string_keyed_stream_continues_its_versions() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(10)))

        openSession().use { session ->
            session.events.append(key, StringLedgerEntryPosted(BigDecimal(5)))
            session.saveChanges()
        }

        val query = openSession()
        val events = query.events.fetchStream(key)

        assertEquals(3, events.size)
        assertEquals(3L, events.last().version())
    }

    @Test
    fun events_on_a_string_keyed_stream_carry_the_key() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(1)))

        val query = openSession()
        val events = query.events.fetchStream(key)

        assertTrue(events.all { it.streamKey() == key })

        // The negative half of the contract: on a string-keyed stream the Guid slot is left at its default rather
        // than being filled with a synthesized value. .NET's default is Guid.Empty; the JVM's is null (#7).
        assertTrue(events.all { it.streamId() == null })
    }

    @Test
    fun stream_state_reports_the_key_and_version() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(1)), StringLedgerEntryPosted(BigDecimal(2)))

        val query = openSession()
        val state = shouldNotBeNull(query.events.fetchStreamState(key))

        assertEquals(key, state.key())
        assertEquals(3L, state.version())
    }

    @Test
    fun stream_state_for_an_unknown_key_is_null() {
        val query = openSession()

        assertNull(query.events.fetchStreamState(streamKey()))
    }

    @Test
    fun fetch_stream_bounded_by_version_on_a_string_key() {
        val key = aLedger(
            StringLedgerEntryPosted(BigDecimal(10)),
            StringLedgerEntryPosted(BigDecimal(20)),
            StringLedgerEntryPosted(BigDecimal(30)),
        )

        val query = openSession()
        val events = query.events.fetchStream(key, 2)

        assertEquals(2, events.size)
        assertEquals(2L, events.last().version())
    }

    @Test
    fun fetch_stream_from_a_starting_version_on_a_string_key() {
        val key = aLedger(
            StringLedgerEntryPosted(BigDecimal(10)),
            StringLedgerEntryPosted(BigDecimal(20)),
            StringLedgerEntryPosted(BigDecimal(30)),
        )

        val query = openSession()
        val events = query.events.fetchStream(key, fromVersion = 3)

        assertTrue(events.all { it.version() >= 3 })
        assertEquals(2, events.size)
    }

    @Test
    fun append_optimistic_against_an_existing_string_keyed_stream() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(10)))

        openSession().use { session ->
            session.events.appendOptimistic(key, StringLedgerEntryPosted(BigDecimal(5)))
            session.saveChanges()
        }

        val query = openSession()
        assertEquals(3L, shouldNotBeNull(query.events.fetchStreamState(key)).version())
    }

    @Test
    fun append_exclusive_against_an_existing_string_keyed_stream() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(10)))

        openSession().use { session ->
            session.events.appendExclusive(key, StringLedgerEntryPosted(BigDecimal(5)))
            session.saveChanges()
        }

        val query = openSession()
        assertEquals(3L, shouldNotBeNull(query.events.fetchStreamState(key)).version())
    }

    @Test
    fun aggregate_a_string_keyed_stream_live() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(40)), StringLedgerEntryPosted(BigDecimal(2)))

        val query = openSession()
        val ledger = shouldNotBeNull(query.events.aggregateStream<StringLedger>(key))

        assertEquals("Hilda", ledger.owner)
        assertEquals(0, BigDecimal(42).compareTo(ledger.balance))
        assertEquals(2, ledger.entryCount)
    }

    @Test
    fun aggregate_a_string_keyed_stream_at_an_earlier_version() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(40)), StringLedgerEntryPosted(BigDecimal(2)))

        val query = openSession()
        val ledger = shouldNotBeNull(query.events.aggregateStream<StringLedger>(key, 2))

        assertEquals(0, BigDecimal(40).compareTo(ledger.balance))
        assertEquals(1, ledger.entryCount)
    }

    @Test
    fun aggregate_an_unknown_string_key_is_null() {
        val query = openSession()
        val ledger = query.events.aggregateStream<StringLedger>(streamKey())

        assertNull(ledger)
    }

    @Test
    fun fetch_for_writing_a_string_keyed_stream_that_does_not_exist_yet() {
        val key = streamKey()

        val session = openSession()
        val stream = session.events.fetchForWriting<StringLedger>(key)

        assertNull(stream.aggregate())
        assertEquals(key, stream.key())
        assertEquals(0L, stream.startingVersion())
    }

    @Test
    fun fetch_for_writing_an_existing_string_keyed_stream() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(15)))

        val session = openSession()
        val stream = session.events.fetchForWriting<StringLedger>(key)

        val aggregate = shouldNotBeNull(stream.aggregate())
        assertEquals(0, BigDecimal(15).compareTo(aggregate.balance))
        assertEquals(key, stream.key())
        assertEquals(2L, stream.startingVersion())

        stream.appendOne(StringLedgerEntryPosted(BigDecimal(5)))
        session.saveChanges()

        val query = openSession()
        val ledger = query.events.aggregateStream<StringLedger>(key)
        assertEquals(0, BigDecimal(20).compareTo(ledger!!.balance))
    }

    @Test
    fun fetch_for_writing_a_string_key_with_a_stale_expected_version_fails() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(15)))

        // As in the Guid suite: wrap the whole fetch-append-save sequence and assert the shared
        // ConcurrencyException base, so a store is free to detect the conflict eagerly or at commit.
        assertThrows(ConcurrencyException::class.java) {
            openSession().use { session ->
                val stream = session.events.fetchForWriting<StringLedger>(key, 1)
                stream.appendOne(StringLedgerEntryPosted(BigDecimal(1)))
                session.saveChanges()
            }
        }
    }

    @Test
    fun fetch_for_exclusive_writing_a_string_keyed_stream() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(15)))

        val session = openSession()
        val stream = session.events.fetchForExclusiveWriting<StringLedger>(key)

        val aggregate = shouldNotBeNull(stream.aggregate())
        assertEquals(0, BigDecimal(15).compareTo(aggregate.balance))
        assertEquals(key, stream.key())

        stream.appendOne(StringLedgerEntryPosted(BigDecimal(7)))
        session.saveChanges()

        val query = openSession()
        val ledger = query.events.aggregateStream<StringLedger>(key)
        assertEquals(0, BigDecimal(22).compareTo(ledger!!.balance))
    }

    @Test
    fun write_to_aggregate_by_string_key() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(100)))

        openSession().use { session ->
            session.events.writeToAggregate<StringLedger>(key) { stream ->
                assertEquals(0, BigDecimal(100).compareTo(shouldNotBeNull(stream.aggregate()).balance))
                stream.appendOne(StringLedgerEntryPosted(BigDecimal(-40)))
            }
        }

        val query = openSession()
        assertEquals(0, BigDecimal(60).compareTo(query.events.aggregateStream<StringLedger>(key)!!.balance))
    }

    @Test
    fun fetch_latest_by_string_key() {
        val key = aLedger(StringLedgerEntryPosted(BigDecimal(11)), StringLedgerEntryPosted(BigDecimal(31)))

        val session = openSession()
        val ledger = shouldNotBeNull(session.events.fetchLatest<StringLedger>(key))

        assertEquals(0, BigDecimal(42).compareTo(ledger.balance))
    }

    @Test
    fun fetch_many_for_writing_by_key_returns_one_handle_per_key_in_order() {
        val existing = aLedger(StringLedgerEntryPosted(BigDecimal(25)))
        val missing = streamKey()

        openSession().use { session ->
            val streams = session.events.fetchManyForWriting<StringLedger>(listOf(missing, existing))

            assertEquals(listOf(missing, existing), streams.map { it.key() })
            assertNull(streams[0].aggregate())
            assertEquals(0L, streams[0].startingVersion())
            shouldNotBeNull(streams[1].aggregate())
            assertEquals(2L, streams[1].startingVersion())

            streams[0].appendOne(StringLedgerOpened("Gunnar"))
            streams[1].appendOne(StringLedgerEntryPosted(BigDecimal(5)))
            session.saveChanges()
        }

        val query = openSession()
        assertEquals(1, query.events.fetchStream(missing).size)
        assertEquals(3, query.events.fetchStream(existing).size)
    }

    @Test
    fun fetch_many_for_writing_by_key_rejects_a_repeated_key() {
        val key = aLedger()

        val session = openSession()
        assertThrows(IllegalArgumentException::class.java) { session.events.fetchManyForWriting<StringLedger>(listOf(key, key)) }
    }
}
