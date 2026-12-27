package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.EventTag
import net.jasperfx.events.PagedEvents
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.compliance.fixture.ComplianceEventTagReadsConjoinedFixture
import net.jasperfx.marten.compliance.fixture.ComplianceEventTagReadsFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- Tote events and tags, shared by the tag read and tag value listing suites ----

data class ToteScanned(val where: String)

data class ToteDelivered(val to: String)

data class ToteNoted(val note: String)

/** A Guid-valued tag, so the canonical string form of a Guid is exercised. */
data class DepotId(val value: UUID)

/** A string-valued tag, so values can be chosen to sort the same on every engine. */
data class RouteCode(val value: String)

/**
 * jasperfx#1318: `EventQuery.includeTags` and `queryByTags(query, includeTags)`. JasperFx.Events.ComplianceTests'
 * `Suites/EventTagReadCompliance.cs` at JasperFx 3.35.0. Asked for, every returned event carries all of its tags, not
 * only the one a tag filter selected it by, and an event with none carries an empty list, never null.
 *
 * Each tag is compared as the [EventTag] it was appended as: the registered tag type and the strong-typed value. The
 * order of an event's tags is not part of the contract.
 */
class EventTagReadCompliance : EventStoreComplianceSuite<ComplianceEventTagReadsFixture>(ComplianceEventTagReadsFixture::class.java) {
    private companion object {
        const val TENANT_A = "acme"
        const val TENANT_B = "globex"
    }

    private fun query(query: EventQuery.Builder): PagedEvents = openSession().events.queryEvents(query.build())

    /** Append one event, tagged with whatever is given (or nothing), in its own save. */
    private fun append(tenantId: String?, data: Any, vararg tags: Any) {
        val session = resources.add(if (tenantId == null) store.lightweightSession() else store.lightweightSession(tenantId))
        val wrapped = session.events.buildEvent(data)
        if (tags.isNotEmpty()) wrapped.withTags(tags.asList())
        session.events.append(UUID.randomUUID(), wrapped)
        session.saveChanges()
    }

    private fun shouldCarryExactly(event: EventEnvelope<*>, vararg tags: Any) {
        assertNotNull(event.tags(), "${event.eventTypeName()} at ${event.sequence()} was read with its tags, so tags() is never null")
        assertEquals(tags.map { EventTag(it.javaClass, it) }.toSet(), event.tags().toSet())
        assertEquals(tags.size, event.tags().size)
    }

    private inline fun <reified T : Any> single(result: PagedEvents): EventEnvelope<*> = result.events().single { it.data() is T }

    @Test
    fun an_event_query_including_tags_carries_every_tag_of_each_event() {
        val depot = DepotId(UUID.randomUUID())
        val route = RouteCode("north01")

        append(null, ToteScanned("Leeds"), depot, route)
        append(null, ToteDelivered("York"), route)

        val result = query(EventQuery.builder().includeTags(true).pageSize(100))

        assertEquals(2, result.events().size)
        shouldCarryExactly(single<ToteScanned>(result), depot, route)
        shouldCarryExactly(single<ToteDelivered>(result), route)
    }

    @Test
    fun an_untagged_event_read_with_its_tags_carries_an_empty_list() {
        append(null, ToteNoted("fragile"))

        val result = query(EventQuery.builder().includeTags(true).pageSize(100))

        // Empty, not null: "read, and there are none" is a different answer from "not read"
        shouldCarryExactly(result.events().single())
    }

    @Test
    fun including_tags_returns_the_same_events_and_total() {
        append(null, ToteScanned("Leeds"), DepotId(UUID.randomUUID()))
        append(null, ToteNoted("fragile"))
        append(null, ToteDelivered("York"), RouteCode("north01"))

        val without = query(EventQuery.builder().pageSize(2))
        val with = query(EventQuery.builder().pageSize(2).includeTags(true))

        assertEquals(without.totalCount(), with.totalCount())
        assertEquals(without.events().map { it.sequence() }, with.events().map { it.sequence() })
    }

    @Test
    fun a_later_page_carries_its_own_events_tags() {
        append(null, ToteScanned("Leeds"), RouteCode("north01"))
        append(null, ToteScanned("York"), RouteCode("north02"))
        append(null, ToteScanned("Hull"), RouteCode("north03"))

        val result = query(EventQuery.builder().pageSize(2).pageNumber(2).includeTags(true))

        shouldCarryExactly(result.events().single(), RouteCode("north03"))
    }

    @Test
    fun a_tag_condition_query_including_tags_carries_the_tags_it_did_not_select_on() {
        val depot = DepotId(UUID.randomUUID())
        val route = RouteCode("north01")

        append(null, ToteScanned("Leeds"), depot, route)
        append(null, ToteScanned("Hull"), RouteCode("south01"))

        val result = query(EventQuery.builder().tagConditions(EventTagQuery().or(route)).includeTags(true).pageSize(100))

        // Selected by its route, and still carrying its depot
        shouldCarryExactly(result.events().single(), depot, route)
    }

    @Test
    fun a_tag_values_query_including_tags_carries_every_tag() {
        val depot = DepotId(UUID.randomUUID())
        val route = RouteCode("north01")

        append(null, ToteScanned("Leeds"), depot, route)
        append(null, ToteScanned("Hull"), DepotId(UUID.randomUUID()))

        val result = query(EventQuery.builder().tagValue("depot", depot.value.toString()).includeTags(true).pageSize(100))

        shouldCarryExactly(result.events().single(), depot, route)
    }

    @Test
    fun an_event_matching_several_conditions_carries_each_tag_once() {
        val depot = DepotId(UUID.randomUUID())
        val route = RouteCode("north01")

        append(null, ToteScanned("Leeds"), depot, route)

        val result = query(EventQuery.builder().tagConditions(EventTagQuery().or(route).or(depot)).includeTags(true).pageSize(100))

        shouldCarryExactly(result.events().single(), depot, route)
    }

    @Test
    fun query_by_tags_including_tags_carries_every_tag() {
        val depot = DepotId(UUID.randomUUID())
        val route = RouteCode("north01")

        append(null, ToteScanned("Leeds"), depot, route)
        append(null, ToteDelivered("York"), depot)
        append(null, ToteScanned("Hull"), DepotId(UUID.randomUUID()))

        val events = openSession().events.queryByTags(EventTagQuery().or(depot), true)

        assertEquals(2, events.size)
        assertEquals(events.map { it.sequence() }.sorted(), events.map { it.sequence() })
        shouldCarryExactly(events.single { it.data() is ToteScanned }, depot, route)
        shouldCarryExactly(events.single { it.data() is ToteDelivered }, depot)
    }

    @Test
    fun query_by_tags_without_including_tags_answers_as_the_original_overload() {
        val depot = DepotId(UUID.randomUUID())

        append(null, ToteScanned("Leeds"), depot, RouteCode("north01"))
        append(null, ToteDelivered("York"), depot)

        val session = openSession()
        val query = EventTagQuery().or(depot)
        val original = session.events.queryByTags(query)
        val overload = session.events.queryByTags(query, false)

        assertEquals(original.map { it.sequence() }, overload.map { it.sequence() })
        assertEquals(2, original.size)
    }

    @Test
    fun a_tenant_query_reads_its_own_events_tags(conjoined: ComplianceEventTagReadsConjoinedFixture) {
        use(conjoined)

        val route = RouteCode("north01")
        val depotA = DepotId(UUID.randomUUID())
        val depotB = DepotId(UUID.randomUUID())

        // The same route in two tenants, each with its own depot
        append(TENANT_A, ToteScanned("Leeds"), route, depotA)
        append(TENANT_B, ToteScanned("Lisbon"), route, depotB)

        val result = query(EventQuery.builder().tenantId(TENANT_A).includeTags(true).pageSize(100))

        shouldCarryExactly(result.events().single(), route, depotA)
    }
}
