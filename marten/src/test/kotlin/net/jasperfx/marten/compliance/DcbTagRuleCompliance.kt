package net.jasperfx.marten.compliance

import java.math.BigDecimal
import java.util.UUID
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.compliance.fixture.ComplianceDcbTagRuleTypesFixture
import net.jasperfx.marten.compliance.fixture.ComplianceDcbTagRulesFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.fetchForWritingByTags
import net.jasperfx.projections.Aggregate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

interface RuleInvoiceEvent {
    val invoice: UUID
}

data class RuleInvoiceId(val value: UUID)

data class RuleLineId(val value: UUID)

/** A tag type no tag rule suite ever registers. */
data class RuleUnregisteredId(val value: UUID)

data class RuleInvoiceRaised(override val invoice: UUID, val amount: BigDecimal) : RuleInvoiceEvent

data class RuleLineInvoiced(override val invoice: UUID, val line: UUID) : RuleInvoiceEvent

data class RuleUnrelatedThingHappened(val description: String)

/** The boundary aggregate the tag rule suite fetches for writing: no identity, defined by its tag query. */
@Aggregate
class RuleInvoiceTotal {
    var total: BigDecimal = BigDecimal.ZERO
    var lines: Int = 0

    fun apply(e: RuleInvoiceRaised) { total += e.amount }

    fun apply(@Suppress("UNUSED_PARAMETER") e: RuleLineInvoiced) { lines++ }
}

/**
 * Tag rules (jasperfx#1343): `tagWith` and `tagEventsBy` derive DCB tags from an event's own data wherever the event is
 * built. JasperFx.Events.ComplianceTests' `Suites/DcbTagRuleCompliance.cs` at JasperFx 3.35.0, lifted from Marten's
 * `declarative_event_tag_rules`.
 */
class DcbTagRuleCompliance : EventStoreComplianceSuite<ComplianceDcbTagRulesFixture>(ComplianceDcbTagRulesFixture::class.java) {
    private fun query(tag: Any): List<EventEnvelope<*>> = openSession().events.queryByTags(EventTagQuery().or(tag))

    @Test
    fun a_rule_tags_an_ordinary_append() {
        val invoice = UUID.randomUUID()
        val line = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(UUID.randomUUID(), RuleInvoiceRaised(invoice, BigDecimal("12.5")))
            session.events.append(UUID.randomUUID(), RuleLineInvoiced(invoice, line))
            session.saveChanges()
        }

        // The interface rule reaches both events, across the two streams they were appended to
        assertEquals(2, query(RuleInvoiceId(invoice)).size)

        // The second rule contributes a different tag type to one of the same events
        assertEquals(line, (query(RuleLineId(line)).single().data() as RuleLineInvoiced).line)
    }

    @Test
    fun an_event_no_rule_matches_is_left_alone() {
        openSession().use { session ->
            session.events.startStream(UUID.randomUUID(), RuleUnrelatedThingHappened("nothing to see"))
            session.saveChanges()
        }

        assertEquals(0, query(RuleInvoiceId(UUID.randomUUID())).size)
    }

    @Test
    fun a_rule_that_returns_null_leaves_the_event_untagged(tagTypesOnly: ComplianceDcbTagRuleTypesFixture) {
        useStoreOf(tagTypesOnly) { events ->
            events.tagWith(RuleInvoiceRaised::class.java) { e -> if (e.amount > BigDecimal.ZERO) RuleInvoiceId(e.invoice) else null }
        }

        val free = UUID.randomUUID()
        val paid = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(UUID.randomUUID(), RuleInvoiceRaised(free, BigDecimal.ZERO))
            session.events.startStream(UUID.randomUUID(), RuleInvoiceRaised(paid, BigDecimal("5")))
            session.saveChanges()
        }

        assertEquals(0, query(RuleInvoiceId(free)).size)
        assertEquals(1, query(RuleInvoiceId(paid)).size)
    }

    @Test
    fun a_typed_rule_tags_exactly_like_an_untyped_one(tagTypesOnly: ComplianceDcbTagRuleTypesFixture) {
        useStoreOf(tagTypesOnly) { events ->
            // jasperfx#1356: the same rules as the default configuration, declaring their tag types. The first is still
            // declared on the interface, and still returns null to leave an event untagged.
            events.tagWith(RuleInvoiceEvent::class.java, RuleInvoiceId::class.java) { e ->
                if (e is RuleInvoiceRaised && e.amount.signum() == 0) null else RuleInvoiceId(e.invoice)
            }
            events.tagWith(RuleLineInvoiced::class.java, RuleLineId::class.java) { e -> RuleLineId(e.line) }
        }

        val free = UUID.randomUUID()
        val paid = UUID.randomUUID()
        val line = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(UUID.randomUUID(), RuleInvoiceRaised(free, BigDecimal.ZERO))
            session.events.startStream(UUID.randomUUID(), RuleInvoiceRaised(paid, BigDecimal("7")))
            session.events.append(UUID.randomUUID(), RuleLineInvoiced(paid, line))
            session.events.startStream(UUID.randomUUID(), RuleUnrelatedThingHappened("no tags here"))
            session.saveChanges()
        }

        assertEquals(0, query(RuleInvoiceId(free)).size)

        // The interface rule reaches both events of the paid invoice, across the two streams
        assertEquals(2, query(RuleInvoiceId(paid)).size)

        assertEquals(line, (query(RuleLineId(line)).single().data() as RuleLineInvoiced).line)
    }

    @Test
    fun an_explicit_tag_wins_over_the_rule() {
        val claimed = UUID.randomUUID()
        val overridden = UUID.randomUUID()

        openSession().use { session ->
            // Tagged by hand before any buildEvent, so the explicit tag is there when the rule runs
            val explicitly = Event.of(RuleInvoiceRaised(claimed, BigDecimal.ONE))
            explicitly.withTag(RuleInvoiceId(overridden))

            session.events.startStream(UUID.randomUUID(), explicitly)
            session.saveChanges()
        }

        assertEquals(1, query(RuleInvoiceId(overridden)).size)

        // A tag type already on the event is left alone rather than added a second time
        assertEquals(0, query(RuleInvoiceId(claimed)).size)
    }

    @Test
    fun a_rule_and_an_explicit_tag_of_another_type_both_land() {
        val invoice = UUID.randomUUID()
        val line = UUID.randomUUID()

        openSession().use { session ->
            val raised = session.events.buildEvent(RuleInvoiceRaised(invoice, BigDecimal("3")))
            raised.withTag(RuleLineId(line))
            session.events.startStream(UUID.randomUUID(), raised)
            session.saveChanges()
        }

        assertEquals(1, query(RuleInvoiceId(invoice)).size)
        assertEquals(1, query(RuleLineId(line)).size)
    }

    @Test
    fun one_store_wide_rule_can_carry_every_tag(tagTypesOnly: ComplianceDcbTagRuleTypesFixture) {
        useStoreOf(tagTypesOnly) { events ->
            events.tagEventsBy { data ->
                when (data) {
                    is RuleLineInvoiced -> listOf(RuleInvoiceId(data.invoice), RuleLineId(data.line))
                    is RuleInvoiceEvent -> listOf(RuleInvoiceId(data.invoice))
                    else -> emptyList<Any>()
                }
            }
        }

        val invoice = UUID.randomUUID()
        val line = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(UUID.randomUUID(), RuleInvoiceRaised(invoice, BigDecimal("4")))
            session.events.startStream(UUID.randomUUID(), RuleLineInvoiced(invoice, line))
            session.events.startStream(UUID.randomUUID(), RuleUnrelatedThingHappened("no tags here"))
            session.saveChanges()
        }

        assertEquals(2, query(RuleInvoiceId(invoice)).size)
        assertTrue(query(RuleLineId(line)).single().data() is RuleLineInvoiced)
    }

    @Test
    fun a_rule_producing_an_unregistered_tag_type_says_so(tagTypesOnly: ComplianceDcbTagRuleTypesFixture) {
        useStoreOf(tagTypesOnly) { events ->
            events.tagWith(RuleUnrelatedThingHappened::class.java) { RuleUnregisteredId(UUID.randomUUID()) }
        }

        val ex = assertThrows<IllegalStateException> {
            openSession().use { session ->
                session.events.startStream(UUID.randomUUID(), RuleUnrelatedThingHappened("boom"))
                session.saveChanges()
            }
        }

        assertTrue(ex.message!!.contains("not a registered tag type"), ex.message)
        assertTrue(ex.message!!.contains("RuleUnregisteredId"), ex.message)
    }

    @Test
    fun a_rule_tags_what_a_boundary_appends() {
        val invoice = UUID.randomUUID()
        val query = EventTagQuery().or(RuleInvoiceId(invoice))

        openSession().use { session ->
            session.events.startStream(UUID.randomUUID(), RuleInvoiceRaised(invoice, BigDecimal.TEN))
            session.saveChanges()
        }

        openSession().use { session ->
            val boundary = session.events.fetchForWritingByTags<RuleInvoiceTotal>(query)
            assertEquals(0, BigDecimal.TEN.compareTo(shouldNotBeNull(boundary.aggregate()).total))

            // No withTag: the rules tag it, and the boundary routes by those tags
            boundary.appendOne(RuleLineInvoiced(invoice, UUID.randomUUID()))
            session.saveChanges()
        }

        val total = shouldNotBeNull(openSession().events.aggregateByTags(RuleInvoiceTotal::class.java, query))
        assertEquals(0, BigDecimal.TEN.compareTo(total.total))
        assertEquals(1, total.lines)
    }

    @Test
    fun a_rule_derived_tag_is_part_of_the_consistency_boundary() {
        val invoice = UUID.randomUUID()

        val session1 = openSession()
        val boundary = session1.events.fetchForWritingByTags<RuleInvoiceTotal>(EventTagQuery().or(RuleInvoiceId(invoice)))

        // Someone else raises the invoice, tagged only by the rule
        openSession().use { session2 ->
            session2.events.startStream(UUID.randomUUID(), RuleInvoiceRaised(invoice, BigDecimal.ONE))
            session2.saveChanges()
        }

        boundary.appendOne(RuleLineInvoiced(invoice, UUID.randomUUID()))

        assertThrows<DcbConcurrencyException> { session1.saveChanges() }
    }
}
