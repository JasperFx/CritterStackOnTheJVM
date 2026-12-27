package net.jasperfx.marten.compliance

import java.util.UUID
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.tags.TagValuePage
import net.jasperfx.events.tags.TagValueQuery
import net.jasperfx.events.tags.TagValueSummary
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.compliance.fixture.ComplianceTagValuesConjoinedFixture
import net.jasperfx.marten.compliance.fixture.ComplianceTagValuesFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * jasperfx#1317: `store.advanced.fetchTagValues`, one tag type's values listed by value with keyset paging, each with
 * how many events that are not archived carry it and the first and last of their sequences.
 * JasperFx.Events.ComplianceTests' `Suites/TagValueListingCompliance.cs` at JasperFx 3.35.0. Its fact about archived
 * events waits for the archiving of streams.
 */
class TagValueListingCompliance : EventStoreComplianceSuite<ComplianceTagValuesFixture>(ComplianceTagValuesFixture::class.java) {
    private fun list(tagName: String, configure: (TagValueQuery.Builder) -> Unit = {}): TagValuePage =
        store.advanced.fetchTagValues(TagValueQuery.builder(tagName).also(configure).build())

    private fun open(tenantId: String?): DocumentSession =
        if (tenantId == null) openSession() else resources.add(store.lightweightSession(tenantId))

    /** One event in its own stream and save, handed back as stored, so its sequence is the store's. */
    private fun appendAs(tenantId: String?, data: Any, vararg tags: Any): EventEnvelope<*> {
        val streamId = UUID.randomUUID()
        open(tenantId).use { appendTaggedEvent(it, streamId, data, *tags) }
        return open(tenantId).use { it.events.fetchStream(streamId).last() }
    }

    private fun append(data: Any, vararg tags: Any): EventEnvelope<*> = appendAs(null, data, *tags)

    private fun seedRoutes(vararg routes: String) = routes.forEach { append(ToteScanned(it), RouteCode(it)) }

    private fun valuesOf(page: TagValuePage): List<String> = page.values().map { it.value() }

    private fun shouldBeEmpty(page: TagValuePage) = assertEquals(TagValuePage.empty(), page)

    @Test
    fun a_tag_no_event_carries_lists_no_values() {
        append(ToteNoted("fragile"))

        shouldBeEmpty(list("RouteCode"))
    }

    @Test
    fun each_value_is_listed_once_with_its_event_count_and_sequence_span() {
        val first = append(ToteScanned("Leeds"), RouteCode("north01"))
        val other = append(ToteScanned("Hull"), RouteCode("south01"))
        append(ToteNoted("not tagged"))
        append(ToteScanned("York"), RouteCode("north01"))
        val last = append(ToteDelivered("Ripon"), RouteCode("north01"))

        val page = list("RouteCode")

        assertEquals(
            listOf(
                TagValueSummary("north01", 3, first.sequence(), last.sequence()),
                TagValueSummary("south01", 1, other.sequence(), other.sequence()),
            ),
            page.values(),
        )
        assertNull(page.nextAfter())
    }

    @Test
    fun values_are_listed_in_order_whatever_order_they_were_appended_in() {
        seedRoutes("route03", "route01", "route04", "route02")

        assertEquals(listOf("route01", "route02", "route03", "route04"), valuesOf(list("RouteCode")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["RouteCode", "routecode", "route", "ROUTE"])
    fun the_tag_is_named_by_its_clr_name_or_its_suffix_in_any_case(tagName: String) {
        seedRoutes("route01")

        assertEquals(listOf("route01"), valuesOf(list(tagName)))
    }

    @Test
    fun an_unknown_tag_name_is_refused_not_answered_empty() {
        assertThrows<IllegalArgumentException> { list("NoSuchTag") }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, -1])
    fun a_page_size_below_one_is_refused(pageSize: Int) {
        assertThrows<IllegalArgumentException> { list("RouteCode") { it.pageSize(pageSize) } }
    }

    @Test
    fun only_the_named_tag_types_values_are_listed() {
        append(ToteScanned("Leeds"), DepotId(UUID.randomUUID()), RouteCode("north01"))
        append(ToteScanned("Hull"), DepotId(UUID.randomUUID()))

        assertEquals(listOf("north01"), valuesOf(list("RouteCode")))
        assertEquals(2, list("DepotId").values().size)
    }

    @Test
    fun an_event_carrying_two_tag_types_counts_for_each() {
        val depot = DepotId(UUID.randomUUID())
        val scanned = append(ToteScanned("Leeds"), depot, RouteCode("north01"))

        assertEquals(TagValueSummary("north01", 1, scanned.sequence(), scanned.sequence()), list("route").values().single())
        assertEquals(TagValueSummary(depot.value.toString(), 1, scanned.sequence(), scanned.sequence()), list("depot").values().single())
    }

    @Test
    fun a_guid_value_is_listed_in_its_canonical_form() {
        val depot = DepotId(UUID.randomUUID())
        append(ToteScanned("Leeds"), depot)

        // Lowercase and hyphenated, the form the tagValues filter of an EventQuery takes back
        assertEquals(depot.value.toString(), list("DepotId").values().single().value())
    }

    @Test
    fun paging_walks_every_value_once_and_ends_on_the_last_page() {
        seedRoutes("route05", "route02", "route07", "route01", "route06", "route03", "route04")

        val first = list("RouteCode") { it.pageSize(3) }
        assertEquals(listOf("route01", "route02", "route03"), valuesOf(first))
        assertEquals("route03", first.nextAfter())

        val second = list("RouteCode") { it.pageSize(3).after(first.nextAfter()) }
        assertEquals(listOf("route04", "route05", "route06"), valuesOf(second))
        assertEquals("route06", second.nextAfter())

        val third = list("RouteCode") { it.pageSize(3).after(second.nextAfter()) }
        assertEquals(listOf("route07"), valuesOf(third))
        assertNull(third.nextAfter())
    }

    @Test
    fun a_full_last_page_is_not_followed_by_an_empty_one() {
        seedRoutes("route01", "route02", "route03")

        val page = list("RouteCode") { it.pageSize(3) }

        assertEquals(listOf("route01", "route02", "route03"), valuesOf(page))
        assertNull(page.nextAfter())
    }

    @Test
    fun after_is_exclusive_and_need_not_be_a_listed_value() {
        seedRoutes("route01", "route03", "route05")

        assertEquals(listOf("route05"), valuesOf(list("RouteCode") { it.after("route03") }))

        // A value no event carries is still a position: a page can start after a value deleted since
        assertEquals(listOf("route03", "route05"), valuesOf(list("RouteCode") { it.after("route02") }))

        shouldBeEmpty(list("RouteCode") { it.after("route05") })
    }

    @Test
    fun a_prefix_narrows_the_values_and_pages_with_after() {
        seedRoutes("north01", "south01", "north02", "north03", "east0001")

        assertEquals(listOf("north01", "north02", "north03"), valuesOf(list("RouteCode") { it.prefix("north") }))

        val first = list("RouteCode") { it.prefix("north").pageSize(2) }
        assertEquals(listOf("north01", "north02"), valuesOf(first))
        assertEquals("north02", first.nextAfter())

        val second = list("RouteCode") { it.prefix("north").pageSize(2).after(first.nextAfter()) }
        assertEquals(listOf("north03"), valuesOf(second))
        assertNull(second.nextAfter())
    }

    @Test
    fun a_prefix_is_matched_case_insensitively() {
        val depot = DepotId(UUID.randomUUID())
        append(ToteScanned("Leeds"), depot)
        seedRoutes("north01", "south01")

        assertEquals(listOf("north01"), valuesOf(list("RouteCode") { it.prefix("NORTH") }))

        // An operator's pasted Guid, in the casing another tool rendered it in
        val pasted = depot.value.toString().take(8).uppercase()
        assertEquals(listOf(depot.value.toString()), valuesOf(list("DepotId") { it.prefix(pasted) }))
    }

    @Test
    fun a_tenant_lists_only_its_own_values_and_counts(conjoined: ComplianceTagValuesConjoinedFixture) {
        use(conjoined)

        val a1 = appendAs(TENANT_A, ToteScanned("Leeds"), RouteCode("north01")).sequence()
        val b1 = appendAs(TENANT_B, ToteScanned("Lisbon"), RouteCode("north01")).sequence()
        val a2 = appendAs(TENANT_A, ToteScanned("York"), RouteCode("north01")).sequence()
        val b2 = appendAs(TENANT_B, ToteScanned("Porto"), RouteCode("south01")).sequence()

        assertEquals(listOf(TagValueSummary("north01", 2, a1, a2)), list("RouteCode") { it.tenantId(TENANT_A) }.values())
        assertEquals(
            listOf(TagValueSummary("north01", 1, b1, b1), TagValueSummary("south01", 1, b2, b2)),
            list("RouteCode") { it.tenantId(TENANT_B) }.values(),
        )
        shouldBeEmpty(list("RouteCode") { it.tenantId(TENANT_C) })

        // No tenant: every tenant's events, counted together under one row per value
        assertEquals(
            listOf(TagValueSummary("north01", 3, a1, a2), TagValueSummary("south01", 1, b2, b2)),
            list("RouteCode").values(),
        )
    }

    private companion object {
        const val TENANT_A = "acme"
        const val TENANT_B = "globex"
        const val TENANT_C = "initech"
    }
}
