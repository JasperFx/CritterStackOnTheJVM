package net.jasperfx.projections

import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventSlice
import net.jasperfx.events.StorageConstants
import net.jasperfx.events.StorageOperations
import net.jasperfx.events.StreamAction
import net.jasperfx.events.daemon.AggregationScope
import net.jasperfx.events.daemon.ProjectionStorage
import net.jasperfx.events.grouping.FanoutMode
import net.jasperfx.events.grouping.SliceGroup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

@JvmInline
value class RegionCode(val value: String)

data class Region(val code: String, val name: String)

sealed interface ShopEvent {
    val region: RegionCode
}

data class ShopOpened(override val region: RegionCode, val shop: String) : ShopEvent

data class ShopClosed(override val region: RegionCode, val shop: String) : ShopEvent

data class RegionRetired(val region: RegionCode)

data class Delivery(val drops: List<Drop>)

data class Drop(val region: RegionCode, val parcels: Int)

class RegionSummary {
    var id: RegionCode? = null
    var regionName: String? = null
    var open = 0
    var parcels = 0
}

/** Issue #29: a multi-stream projection as Kotlin writes it, keyed by a value class. */
class RegionSummaryProjection : MultiStreamProjection<RegionSummary, RegionCode>() {
    init {
        identity<ShopEvent, RegionCode> { it.region }
        identity<Drop, RegionCode> { it.region }
        identity<RegionRetired, RegionCode> { it.region }
        // a delivery names no region itself, so its drops are fanned out before the rules group them
        fanOut<Delivery, Drop>(FanoutMode.BEFORE_GROUPING) { it.drops }
        deleteEvent<RegionRetired>()
    }

    override fun evolve(snapshot: RegionSummary?, id: RegionCode, event: EventEnvelope<*>): RegionSummary {
        val summary = snapshot ?: RegionSummary()
        when (val data = event.data()) {
            is ShopOpened -> summary.open++
            is ShopClosed -> summary.open--
            is Drop -> summary.parcels += data.parcels
            else -> {}
        }
        return summary
    }

    override fun enrichEvents(group: SliceGroup<RegionSummary, RegionCode>, session: ProjectionSession) {
        group.enrichWith<RegionSummary, RegionCode, Region>()
            .forEvent(ShopOpened::class.java)
            .forEntityId<String> { it.region.value }
            .addReferences()
    }
}

class KotlinMultiStreamProjectionTests {
    private class Storage<S : Any, ID : Any>(val setId: (S, ID) -> Unit = { _, _ -> }) : ProjectionStorage<S, ID> {
        val documents = LinkedHashMap<ID, S>()
        val deleted = ArrayList<ID>()

        override fun tenantId(): String = StorageConstants.DEFAULT_TENANT_ID
        override fun setIdentity(document: S, identity: ID) = setId(document, identity)
        override fun identity(document: S): ID? = null
        override fun hardDelete(snapshot: S) {}
        override fun unDelete(snapshot: S) {}
        override fun store(snapshot: S) {}
        override fun delete(identity: ID) {}
        override fun hardDelete(snapshot: S, tenantId: String) {}
        override fun unDelete(snapshot: S, tenantId: String) {}
        override fun store(snapshot: S, id: ID, tenantId: String) { documents[id] = snapshot }
        override fun delete(identity: ID, tenantId: String) { documents.remove(identity); deleted.add(identity) }
        override fun loadMany(identities: Collection<ID>): Map<ID, S> = documents.filterKeys { it in identities }
        override fun storeProjection(aggregate: S, lastEvent: EventEnvelope<*>?, scope: AggregationScope) {}
        override fun archiveStream(sliceId: ID, tenantId: String) {}
        override fun load(id: ID): S? = documents[id]
    }

    private class Operations(private val storages: Map<Class<*>, ProjectionStorage<*, *>>) : StorageOperations {
        @Suppress("UNCHECKED_CAST")
        override fun <S : Any?, ID : Any?> fetchProjectionStorage(documentType: Class<S>, tenantId: String): ProjectionStorage<S, ID> =
            storages.getValue(documentType) as ProjectionStorage<S, ID>

        override fun enableSideEffectsOnInlineProjections() = false
        override fun messageSink() = throw UnsupportedOperationException()
        override fun <T : Any?> load(type: Class<T>, id: Any): T = throw UnsupportedOperationException()
        override fun close() {}
    }

    private val north = RegionCode("north")
    private val south = RegionCode("south")

    private fun started(vararg data: Any): StreamAction =
        StreamAction.start(UUID.randomUUID(), *data.map { Event.of(it) }.toTypedArray()).tenantId("red")

    @Test
    fun the_types_are_read_from_the_declaration_and_the_rules_from_the_type_arguments() {
        val projection = RegionSummaryProjection()
        projection.assembleAndAssertValidity()

        assertEquals(RegionSummary::class.java, projection.aggregateType())
        assertEquals(RegionCode::class.java, projection.identityType())
        assertEquals("RegionSummary", projection.name())
        assertTrue(projection.allEventTypes().containsAll(listOf(Delivery::class.java, RegionRetired::class.java)))
        assertEquals(IdentityAccessClass.SCAN_ONLY, projection.identityAccess().accessClass())
    }

    @Test
    fun an_inline_pass_groups_by_a_value_class_identity() {
        val summaries = Storage<RegionSummary, RegionCode> { summary, id -> summary.id = id }
        val operations = Operations(mapOf(RegionSummary::class.java to summaries))

        RegionSummaryProjection().apply(
            operations,
            listOf(
                started(ShopOpened(north, "one"), ShopOpened(south, "two"), ShopOpened(north, "three")),
                started(Delivery(listOf(Drop(north, 4), Drop(south, 1), Drop(north, 2))), ShopClosed(north, "one")),
            ),
        )

        val northSummary = summaries.documents.getValue(north)
        assertEquals(1, northSummary.open)
        assertEquals(6, northSummary.parcels)
        assertEquals(north, northSummary.id)
        assertEquals(1, summaries.documents.getValue(south).parcels)
    }

    @Test
    fun a_delete_event_removes_the_document() {
        val summaries = Storage<RegionSummary, RegionCode>()
        summaries.documents[north] = RegionSummary()

        RegionSummaryProjection().apply(Operations(mapOf(RegionSummary::class.java to summaries)), listOf(started(RegionRetired(north))))

        assertEquals(listOf(north), summaries.deleted)
        assertTrue(summaries.documents.isEmpty())
    }

    @Test
    fun enrichment_refers_a_slice_to_the_entity_its_events_name() {
        val regions = Storage<Region, String>()
        regions.documents["north"] = Region("north", "The North")

        val group = SliceGroup<RegionSummary, RegionCode>("red")
        group.operations(Operations(mapOf(Region::class.java to regions)))
        group.putSlice(EventSlice(north, "red", listOf(Event.of(ShopOpened(north, "one")))))
        group.putSlice(EventSlice(south, "red", listOf(Event.of(ShopOpened(south, "two")))))

        RegionSummaryProjection().enrichEvents(group, group.operations())

        assertEquals("The North", group.findSlice(north).referenced<Region>()?.name)
        assertNull(group.findSlice(south).referenced<Region>())
    }
}
