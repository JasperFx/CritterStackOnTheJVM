package net.jasperfx.marten.compliance

import java.math.BigDecimal
import java.util.UUID
import net.jasperfx.ConcurrencyException
import net.jasperfx.events.AmbiguousTagStreamException
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamState
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.compliance.fixture.ComplianceStreamIdentityTagsFixture
import net.jasperfx.marten.compliance.fixture.ComplianceStreamIdentityTagsPrimaryFixture
import net.jasperfx.marten.compliance.fixture.ComplianceStreamIdentityTagsStringFixture
import net.jasperfx.marten.compliance.fixture.ComplianceStreamIdentityTagsUndeclaredFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.fetchForWritingByTags
import net.jasperfx.projections.Aggregate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A voyage's tag, declared a stream identity: its events live in the voyage's stream. */
data class VoyageId(val value: UUID)

/** A second stream identity tag, for the ambiguity and primary facts. */
data class PassengerId(val value: UUID)

/** A tag routed the old way, with `forAggregate` and no stream identity declaration. */
data class ShipId(val value: UUID)

/** A plain number tag, which cannot key a stream and never decides one. */
data class DeckNumber(val value: Int)

/** A string tag: a stream identity on a store of string keys, refused on one of Guid ids. */
data class BerthCode(val value: String)

data class VoyageBooked(val voyage: VoyageId, val fare: BigDecimal)

data class VoyageCharged(val amount: BigDecimal)

data class VoyageBoarded(val voyage: VoyageId, val passenger: PassengerId)

data class ShipInspected(val inspector: String)

data class BerthAssigned(val note: String)

/** What a decision over one voyage's tag folds. */
@Aggregate
class VoyageSpending {
    var fare: BigDecimal = BigDecimal.ZERO
    var charged: BigDecimal = BigDecimal.ZERO

    fun apply(e: VoyageBooked) { fare = e.fare }

    fun apply(e: VoyageCharged) { charged += e.amount }
}

/** A plain single-stream snapshot of the voyage's stream: it sees what a boundary appended only because of the tag. */
class VoyageLedger {
    var id: UUID? = null
    var total: BigDecimal = BigDecimal.ZERO
    var boardings: Int = 0

    fun apply(e: VoyageCharged) { total += e.amount }

    fun apply(@Suppress("UNUSED_PARAMETER") e: VoyageBoarded) { boardings++ }

    companion object {
        @JvmStatic
        fun create(e: VoyageBooked): VoyageLedger = VoyageLedger().apply { total = e.fare }
    }
}

/** The aggregate [ShipId] is associated with through `forAggregate`. */
class ShipLog

/**
 * jasperfx#1419: a tag type declared a stream identity (`asStreamIdentity()`). An event a boundary appends goes to the
 * stream the tag's value keys; several distinct values are refused unless exactly one tag type is primary; such a tag
 * routes before a `forAggregate` one; and the boundary's own check is what guards the decision.
 * JasperFx.Events.ComplianceTests' `Suites/DcbStreamIdentityTagCompliance.cs` at JasperFx 3.35.0.
 */
class DcbStreamIdentityTagCompliance :
    EventStoreComplianceSuite<ComplianceStreamIdentityTagsFixture>(ComplianceStreamIdentityTagsFixture::class.java) {
    private val voyage = UUID.randomUUID()
    private val ofTheVoyage: EventTagQuery get() = EventTagQuery.forTag(VoyageId(voyage))

    private fun tagged(session: DocumentSession, body: Any, vararg tags: Any): Event<*> =
        session.events.buildEvent(body).also { it.withTags(tags.asList()) }

    private fun money(amount: Long): BigDecimal = BigDecimal.valueOf(amount)

    /** One decision over the voyage's tag. */
    private fun decide(events: (DocumentSession) -> List<Any>) = openSession().use { session ->
        session.events.fetchForWritingByTags<VoyageSpending>(ofTheVoyage).appendMany(events(session))
        session.saveChanges()
    }

    private fun book() = decide { listOf(VoyageBooked(VoyageId(voyage), money(100))) }

    private fun streamState(id: UUID): StreamState? = openSession().events.fetchStreamState(id)

    private fun stream(id: UUID): List<EventEnvelope<*>> = openSession().events.fetchStream(id)

    // ---- routing ----

    @Test
    fun a_boundary_appends_a_voyages_events_to_the_voyages_stream() {
        assertNull(streamState(voyage))

        // The tag inferred from the event's VoyageId member
        book()

        // Tagged explicitly
        decide { s ->
            listOf(tagged(s, VoyageCharged(money(30)), VoyageId(voyage)), tagged(s, VoyageCharged(money(12)), VoyageId(voyage)))
        }

        val events = stream(voyage)
        assertEquals(listOf(VoyageBooked::class.java, VoyageCharged::class.java, VoyageCharged::class.java), events.map { it.data().javaClass })
        assertEquals(listOf(1L, 2L, 3L), events.map { it.version() })

        // The tag is still written, so the boundary and tag queries find them all
        assertEquals(3, openSession().events.queryByTags(ofTheVoyage).size)
    }

    @Test
    fun the_document_over_the_tag_can_be_a_plain_single_stream_snapshot() {
        book()
        decide { s -> listOf(tagged(s, VoyageCharged(money(30)), VoyageId(voyage))) }

        val ledger = shouldNotBeNull(openSession().load(VoyageLedger::class.java, voyage))
        assertEquals(0, money(130).compareTo(ledger.total))
    }

    @Test
    fun a_plain_tag_beside_it_does_not_change_the_stream() {
        decide { s -> listOf(tagged(s, VoyageCharged(money(5)), DeckNumber(4), VoyageId(voyage))) }

        assertEquals(1, stream(voyage).size)
    }

    @Test
    fun a_stream_identity_tag_routes_before_a_for_aggregate_tag_written_ahead_of_it() {
        val ship = UUID.randomUUID()
        decide { s -> listOf(tagged(s, ShipInspected("Ahab"), ShipId(ship), VoyageId(voyage))) }

        assertEquals(1, stream(voyage).size)
        assertNull(streamState(ship))
    }

    @Test
    fun an_event_with_no_stream_identity_tag_routes_by_for_aggregate_as_before() {
        val ship = UUID.randomUUID()
        decide { s -> listOf(tagged(s, ShipInspected("Ahab"), ShipId(ship))) }

        assertEquals(ShipInspected("Ahab"), stream(ship).single().data())
        assertNull(streamState(voyage))
    }

    @Test
    fun without_the_declaration_each_event_gets_a_stream_of_its_own(undeclared: ComplianceStreamIdentityTagsUndeclaredFixture) {
        use(undeclared)

        decide { s -> listOf(VoyageBooked(VoyageId(voyage), money(100)), tagged(s, VoyageCharged(money(5)), VoyageId(voyage))) }

        assertNull(streamState(voyage))

        val events = openSession().events.queryByTags(ofTheVoyage)
        assertEquals(2, events.size)
        assertEquals(2, events.map { it.streamId() }.distinct().size)
    }

    @Test
    fun a_string_stream_identity_keys_a_string_stream(strings: ComplianceStreamIdentityTagsStringFixture) {
        use(strings)

        openSession().use { session ->
            val boundary = session.events.fetchForWritingByTags<VoyageSpending>(EventTagQuery.forTag(BerthCode("B-12")))
            boundary.appendOne(tagged(session, BerthAssigned("north quay"), BerthCode("B-12")))
            session.saveChanges()
        }

        assertEquals(BerthAssigned("north quay"), openSession().events.fetchStream("B-12").single().data())
    }

    // ---- several stream identities ----

    @Test
    fun two_stream_identity_values_and_no_primary_are_refused_and_nothing_is_written() {
        openSession().use { session ->
            val boundary = session.events.fetchForWritingByTags<VoyageSpending>(ofTheVoyage)

            val ex = assertThrows<AmbiguousTagStreamException> {
                boundary.appendOne(VoyageBoarded(VoyageId(voyage), PassengerId(UUID.randomUUID())))
            }
            assertEquals(VoyageBoarded::class.java, ex.eventType)
            assertEquals(2, ex.candidates.size)

            session.saveChanges()
        }

        assertNull(streamState(voyage))
        assertTrue(openSession().events.queryByTags(ofTheVoyage).isEmpty())
    }

    @Test
    fun the_same_value_tagged_twice_is_one_stream() {
        decide { s -> listOf(tagged(s, VoyageCharged(money(5)), VoyageId(voyage), VoyageId(voyage))) }

        assertEquals(1, stream(voyage).size)
    }

    @Test
    fun the_primary_stream_identity_names_the_stream(primary: ComplianceStreamIdentityTagsPrimaryFixture) {
        use(primary)

        val passenger = UUID.randomUUID()
        decide { listOf(VoyageBoarded(VoyageId(voyage), PassengerId(passenger))) }

        assertEquals(1, stream(voyage).size)
        assertNull(streamState(passenger))
    }

    // ---- concurrency ----

    /** The second of two decisions made over the same reads is refused, and the stream holds only the first. */
    @Test
    fun two_decisions_over_one_voyage_conflict_on_the_dcb_check() {
        book()

        val first = openSession()
        val second = openSession()
        val a = first.events.fetchForWritingByTags<VoyageSpending>(ofTheVoyage)
        val b = second.events.fetchForWritingByTags<VoyageSpending>(ofTheVoyage)
        assertEquals(money(100), shouldNotBeNull(a.aggregate()).fare)
        assertEquals(money(100), shouldNotBeNull(b.aggregate()).fare)

        a.appendOne(tagged(first, VoyageCharged(money(80)), VoyageId(voyage)))
        b.appendOne(tagged(second, VoyageCharged(money(70)), VoyageId(voyage)))

        first.saveChanges()
        assertThrows<DcbConcurrencyException> { second.saveChanges() }

        val events = stream(voyage)
        assertEquals(2, events.size)
        assertEquals(VoyageCharged(money(80)), events[1].data())
        assertEquals(2L, events[1].version())
    }

    /** The boundary's append names no expected version; a writer that fetched the same stream keeps its own check. */
    @Test
    fun a_writer_holding_the_stream_still_has_its_version_checked() {
        book()

        val holder = openSession()
        val stream = holder.events.fetchForWriting(VoyageLedger::class.java, voyage)
        assertEquals(1L, stream.currentVersion())

        decide { s -> listOf(tagged(s, VoyageCharged(money(30)), VoyageId(voyage))) }

        stream.appendOne(VoyageCharged(money(1)))
        assertThrows<ConcurrencyException> { holder.saveChanges() }
    }

    // ---- what the store refuses ----

    @Test
    fun a_string_stream_identity_on_a_guid_store_is_refused() {
        val ex = assertThrows<Exception> {
            store.options.toBuilder().databaseSchemaName("compliance_stream_identity_tags_misfit")
                .events { events -> events.registerTagType(BerthCode::class.java, "berth") { it.asStreamIdentity() } }.buildStore().close()
        }

        val messages = generateSequence<Throwable>(ex) { it.cause }.joinToString(System.lineSeparator()) { it.message.orEmpty() }
        assertTrue(messages.contains("BerthCode"), messages)
    }
}
