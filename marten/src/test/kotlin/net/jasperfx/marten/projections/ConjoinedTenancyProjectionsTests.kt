package net.jasperfx.marten.projections

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.grouping.AggregateGrouper
import net.jasperfx.events.grouping.EventGrouping
import net.jasperfx.events.grouping.TenancyGrouping
import net.jasperfx.marten.DocumentAlias
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.TenantIdMetadata
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.Handles
import net.jasperfx.projections.Identity
import net.jasperfx.projections.MultiStreamProjection
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.identity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

// ---- Marten's ConjoinedTenancyProjectionsTests.cs ----

data class ResourceCreatedEvent(val name: String, val organisationId: UUID)
data class ResourceRemovedEvent(val organisationId: UUID)
data class ResourceEnabledEvent(val organisationId: UUID)
data class ResourceDisabledEvent(val organisationId: UUID)

enum class ResourceState { DISABLED, ENABLED }

class TenantResource {
    var id: UUID = UUID(0L, 0L)
    var name: String = ""
    var state: ResourceState = ResourceState.DISABLED
}

/** Marten's `ResourceProjection`. */
@Handles(ResourceCreatedEvent::class, ResourceRemovedEvent::class, ResourceEnabledEvent::class, ResourceDisabledEvent::class)
class ResourceProjection : SingleStreamProjection<TenantResource, UUID, Any>() {
    override fun evolve(snapshot: TenantResource?, id: UUID, event: EventEnvelope<*>): TenantResource? =
        when (val e = event.data()) {
            is ResourceCreatedEvent -> TenantResource().apply { name = e.name; state = ResourceState.ENABLED }
            is ResourceEnabledEvent -> snapshot?.apply { state = ResourceState.ENABLED }
            is ResourceDisabledEvent -> snapshot?.apply { state = ResourceState.DISABLED }
            is ResourceRemovedEvent -> null
            else -> snapshot
        }
}

class ResourcesGlobalSummary {
    var id: UUID = UUID(0L, 0L)
    var totalResourcesCount: Int = 0
}

/** Marten's `ResourcesGlobalSummaryProjection`: one document for every tenant's events. */
@Handles(ResourceCreatedEvent::class, ResourceRemovedEvent::class)
class ResourcesGlobalSummaryProjection : MultiStreamProjection<ResourcesGlobalSummary, UUID>(ResourcesGlobalSummary::class.java, UUID::class.java) {
    init {
        tenancyGrouping(TenancyGrouping.ACROSS_TENANTS)
        identity<ResourceCreatedEvent, UUID> { it.organisationId }
        identity<ResourceRemovedEvent, UUID> { it.organisationId }
    }

    override fun evolve(snapshot: ResourcesGlobalSummary?, id: UUID, event: EventEnvelope<*>): ResourcesGlobalSummary {
        val summary = snapshot ?: ResourcesGlobalSummary()
        when (event.data()) {
            is ResourceCreatedEvent -> summary.totalResourcesCount++
            is ResourceRemovedEvent -> summary.totalResourcesCount--
        }
        return summary
    }
}

class CompanyLocation {
    var id: UUID = UUID(0L, 0L)
    var name: String = ""
}

data class CompanyLocationCreated(val name: String)

/** A document each tenant has one of under the same id: loading it says whose session loads. */
class CompanyRegion(var id: String = "", var name: String = "")

/**
 * Marten's `CompanyLocationCustomProjection`, which asserts the tenant of the session it is handed. The JVM's
 * [ProjectionSession] loads and says nothing of itself, so the tenant is read off the document it loads.
 */
@Handles(CompanyLocationCreated::class)
class CompanyLocationCustomProjection(private val regions: MutableList<String?>) : SingleStreamProjection<CompanyLocation, UUID, Any>() {
    override fun evolveAsync(
        snapshot: CompanyLocation?, id: UUID, session: ProjectionSession, event: EventEnvelope<*>,
    ): CompletionStage<CompanyLocation?> {
        regions.add(session.load(CompanyRegion::class.java, "region")?.name)
        val created = event.data() as CompanyLocationCreated
        return CompletableFuture.completedFuture(CompanyLocation().apply { this.id = id; name = created.name })
    }
}

// ---- Marten's Bug_3946_tenancy_with_for_tenant_and_projection_issues.cs ----

data class TenantAggregateCreated(val id: UUID)
data class TenantEntityCreated(val id: UUID, val aggregateId: UUID)

@DocumentAlias("entity")
class TenantEntity {
    var id: UUID = UUID(0L, 0L)
    @TenantIdMetadata var tenantId: String? = null
}

@DocumentAlias("aggregate")
class TenantAggregate {
    var id: UUID = UUID(0L, 0L)
    @TenantIdMetadata var tenantId: String? = null
    var entities: MutableList<TenantEntity> = ArrayList()
}

@Handles(TenantAggregateCreated::class, TenantEntityCreated::class)
class TenantAggregateProjection : SingleStreamProjection<TenantAggregate, UUID, Any>() {
    override fun evolve(snapshot: TenantAggregate?, id: UUID, event: EventEnvelope<*>): TenantAggregate? {
        when (val e = event.data()) {
            is TenantAggregateCreated -> return TenantAggregate().apply { this.id = e.id; tenantId = event.tenantId() }
            is TenantEntityCreated -> snapshot!!.entities.add(TenantEntity().apply { this.id = e.id })
        }
        return snapshot
    }
}

@Handles(TenantEntityCreated::class)
class TenantEntityProjection : MultiStreamProjection<TenantEntity, UUID>(TenantEntity::class.java, UUID::class.java) {
    init {
        identity<TenantEntityCreated, UUID> { it.id }
    }

    override fun evolve(snapshot: TenantEntity?, id: UUID, event: EventEnvelope<*>): TenantEntity =
        TenantEntity().apply { this.id = (event.data() as TenantEntityCreated).id; tenantId = event.tenantId() }
}

// ---- Marten's rolling_up_by_tenant.cs ----

class RollupA
class RollupB

class TenantRollup {
    @Identity var tenantId: String = ""
    var aCount: Int = 0
    var bCount: Int = 0
}

data class RolledTenant(val value: String)

class StrongTenantRollup {
    @Identity var tenantId: RolledTenant? = null
    var aCount: Int = 0
    var bCount: Int = 0
}

@Handles(RollupA::class, RollupB::class)
class TenantRollupProjection : MultiStreamProjection<TenantRollup, String>(TenantRollup::class.java, String::class.java) {
    init {
        rollUpByTenant()
    }

    override fun evolve(snapshot: TenantRollup?, id: String, event: EventEnvelope<*>): TenantRollup =
        (snapshot ?: TenantRollup()).apply { if (event.data() is RollupA) aCount++ else bCount++ }
}

@Handles(RollupA::class, RollupB::class)
class StrongTenantRollupProjection : MultiStreamProjection<StrongTenantRollup, RolledTenant>(StrongTenantRollup::class.java, RolledTenant::class.java) {
    init {
        rollUpByTenant()
    }

    override fun evolve(snapshot: StrongTenantRollup?, id: RolledTenant, event: EventEnvelope<*>): StrongTenantRollup =
        (snapshot ?: StrongTenantRollup()).apply { if (event.data() is RollupA) aCount++ else bCount++ }
}

// ---- Marten's Bug_2296_tenant_session_in_grouper.cs ----

data class CountEvent(val tag: String)
data class ResetEvent(val reason: String)

class CountsByTag {
    @Identity var tag: String = ""
    var count: Int = 0
}

/** Marten's `EventGrouper`: a reset belongs to every tag its stream has counted, which it reads through its session. */
class ResetGrouper : AggregateGrouper<String> {
    override fun group(session: ProjectionSession, events: List<EventEnvelope<*>>, grouping: EventGrouping<String>) {
        for (reset in events.filter { it.data() is ResetEvent }) {
            (session as QuerySession).events.fetchStream(reset.streamKey()!!, reset.version())
                .mapNotNull { (it.data() as? CountEvent)?.tag }.distinct()
                .forEach { tag -> grouping.addEvent(tag, reset) }
        }
    }
}

@Handles(CountEvent::class, ResetEvent::class)
class CountsByTagProjector : MultiStreamProjection<CountsByTag, String>(CountsByTag::class.java, String::class.java) {
    init {
        identity<CountEvent, String> { it.tag }
        customGrouping(ResetGrouper())
    }

    override fun evolve(snapshot: CountsByTag?, id: String, event: EventEnvelope<*>): CountsByTag =
        (snapshot ?: CountsByTag()).apply { if (event.data() is CountEvent) count++ else count = 0 }
}

/**
 * Inline projections of a store whose events are conjoined by tenant (#49), in the schema `projections_tenancy`: a
 * document goes to the tenant of the events it is made of, whichever session saved them, unless the projection says
 * that it takes every tenant's events. Marten's `ConjoinedTenancyProjectionsTests.cs`,
 * `Bug_3946_tenancy_with_for_tenant_and_projection_issues.cs`, `Bug_2296_tenant_session_in_grouper.cs` and
 * `rolling_up_by_tenant.cs` at 10.7.0; what they run in the asynchronous daemon runs inline here.
 */
class ConjoinedTenancyProjectionsTests : OneOffConfigurationsContext("projections_tenancy") {
    private fun conjoined(configure: (StoreOptions.Builder) -> Unit) = storeOptions { options ->
        options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
        configure(options)
    }

    // Marten: ConjoinedTenancyProjectionsTests.ForEventsAppendedToTenantedSession_AndConjoinedTenancyProjection_ShouldBeUpdated
    @Test
    fun forEventsAppendedToTenantedSession_AndConjoinedTenancyProjection_ShouldBeUpdated() {
        conjoined { options ->
            options.allDocumentsAreMultiTenanted()
            options.document(ResourcesGlobalSummary::class.java) { it.singleTenanted() }
            options.projections {
                it.add(ResourceProjection(), ProjectionLifecycle.INLINE)
                it.add(ResourcesGlobalSummaryProjection(), ProjectionLifecycle.INLINE)
            }
        }
        val organisation = UUID.randomUUID()
        val tenant = UUID.randomUUID().toString()
        val resource = session.forTenant(tenant).events.startStream(UUID.randomUUID(), ResourceCreatedEvent("Test", organisation)).id()
        session.saveChanges()

        fun assertUpdated(state: ResourceState) {
            // C# queries for it, which reads the database
            val loaded = store.querySession(tenant).use { it.load(TenantResource::class.java, resource) }!!
            assertEquals("Test", loaded.name)
            assertEquals(state, loaded.state)
        }
        assertUpdated(ResourceState.ENABLED)

        for ((event, state) in listOf(
            ResourceEnabledEvent(organisation) to ResourceState.ENABLED,
            ResourceDisabledEvent(organisation) to ResourceState.DISABLED,
            ResourceEnabledEvent(organisation) to ResourceState.ENABLED,
        )) {
            session.forTenant(tenant).events.append(resource, event)
            session.saveChanges()
            assertUpdated(state)
        }

        session.forTenant(UUID.randomUUID().toString()).events.startStream(UUID.randomUUID(), ResourceCreatedEvent("doesn't matter", organisation))
        session.saveChanges()

        store.querySession().use { query ->
            assertEquals(2, query.load(ResourcesGlobalSummary::class.java, organisation)!!.totalResourcesCount)
            assertNull(query.load(TenantResource::class.java, resource), "the resource is its tenant's")
        }
    }

    // Marten: ConjoinedTenancyProjectionsTests.ForEventsAppendedToTenantedSession_CustomProjection
    @Test
    fun forEventsAppendedToTenantedSession_CustomProjection() {
        val regions = ArrayList<String?>()
        conjoined { options ->
            options.allDocumentsAreMultiTenanted()
            options.document(CompanyLocation::class.java) { it.softDeleted() }
            options.projections { it.add(CompanyLocationCustomProjection(regions), ProjectionLifecycle.INLINE) }
        }
        val location = UUID.randomUUID()
        for (tenant in listOf("here", "elsewhere")) {
            store.lightweightSession(tenant).use { it.store(CompanyRegion("region", tenant)); it.saveChanges() }
        }

        session.forTenant("elsewhere").events.startStream(location, CompanyLocationCreated("New York"))
        session.saveChanges()

        assertEquals(listOf<String?>("elsewhere"), regions, "the session and the events are of one tenant")
        store.querySession().use { assertNull(it.load(CompanyLocation::class.java, location)) }
        store.querySession("elsewhere").use { assertEquals("New York", it.load(CompanyLocation::class.java, location)!!.name) }
    }

    // Marten: Bug_3946.when_projection_is_multi_stream_then_tenant_is_passed_to_projection_document, without the rebuild
    @Test
    fun when_projection_is_multi_stream_then_tenant_is_passed_to_projection_document() {
        conjoined { options ->
            options.allDocumentsAreMultiTenanted()
            options.projections {
                it.add(TenantEntityProjection(), ProjectionLifecycle.INLINE)
                it.add(TenantAggregateProjection(), ProjectionLifecycle.INLINE)
            }
        }
        val aggregateId = UUID.randomUUID()
        val entityId = UUID.randomUUID()

        session.forTenant("Foo").events.startStream(TenantAggregate::class.java, aggregateId,
            TenantAggregateCreated(aggregateId), TenantEntityCreated(entityId, aggregateId))
        session.saveChanges()

        store.lightweightSession("Foo").use { second ->
            assertEquals(1, second.load(TenantAggregate::class.java, aggregateId)!!.entities.size)
            val entity = second.load(TenantEntity::class.java, entityId)
            assertNotNull(entity)
            assertEquals("Foo", entity!!.tenantId)
        }
        store.querySession().use { assertNull(it.load(TenantEntity::class.java, entityId)) }
    }

    /** The events of Marten's `rolling_up_by_tenant` in three tenants, saved by three sessions. */
    private fun rollUp() {
        val tenants = mapOf("one" to "AB BB BB", "two" to "AA BA BB", "three" to "AA AA BB")
        for ((tenant, streams) in tenants) store.lightweightSession(tenant).use { session ->
            for (stream in streams.split(' ')) {
                session.events.startStream(UUID.randomUUID(), stream.map { if (it == 'A') RollupA() else RollupB() })
            }
            session.saveChanges()
        }
    }

    // Marten: rolling_up_by_tenant.track_totals_by_tenant_id, which runs it in the daemon
    @Test
    fun track_totals_by_tenant_id() {
        conjoined { options -> options.projections { it.add(TenantRollupProjection(), ProjectionLifecycle.INLINE) } }
        rollUp()

        store.querySession().use { query ->
            assertEquals(listOf(1, 3, 4), listOf("one", "two", "three").map { query.load(TenantRollup::class.java, it)!!.aCount })
            assertEquals(listOf(5, 3, 2), listOf("one", "two", "three").map { query.load(TenantRollup::class.java, it)!!.bCount })
        }
    }

    // Marten: rolling_up_by_tenant.track_totals_by_tenant_id_using_strong_typed_id, which runs it in the daemon
    @Test
    fun track_totals_by_tenant_id_using_strong_typed_id() {
        conjoined { options -> options.projections { it.add(StrongTenantRollupProjection(), ProjectionLifecycle.INLINE) } }
        rollUp()

        store.querySession().use { query ->
            assertEquals(listOf(1, 3, 4),
                listOf("one", "two", "three").map { query.load(StrongTenantRollup::class.java, RolledTenant(it))!!.aCount })
        }
    }

    // Marten: Bug_2296.CanQueryTenantedStreamsInAsyncProjectionGrouper, which runs it in the daemon
    @Test
    fun canQueryTenantedStreamsInAsyncProjectionGrouper() {
        conjoined { options ->
            options.allDocumentsAreMultiTenanted()
            options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
            options.projections { it.add(CountsByTagProjector(), ProjectionLifecycle.INLINE) }
        }
        // the same stream key in another tenant has a tag of its own, which the reset must not reach
        store.lightweightSession("other").use { it.events.startStream("stream1", CountEvent("Foo"), CountEvent("Qux")); it.saveChanges() }

        fun counts(tenant: String) = store.querySession(tenant).use { query ->
            listOf("Foo", "Bar", "Baz", "Qux").map { query.load(CountsByTag::class.java, it)?.count }
        }
        store.lightweightSession("myTenant").use { tenanted ->
            tenanted.events.startStream("stream1", listOf("Foo", "Bar", "Bar", "Baz", "Baz", "Baz").map { CountEvent(it) })
            tenanted.saveChanges()
            assertEquals(listOf(1, 2, 3, null), counts("myTenant"))

            tenanted.events.append("stream1", ResetEvent("recount"))
            tenanted.saveChanges()
        }
        assertEquals(listOf(0, 0, 0, null), counts("myTenant"))
        assertEquals(listOf(1, null, null, 1), counts("other"))
    }

    // the JVM's own: two tenants' events in one save, folded into a document of each tenant under one identity
    @Test
    fun one_save_of_two_tenants_writes_the_document_of_each() {
        conjoined { options ->
            options.allDocumentsAreMultiTenanted()
            options.projections { it.add(TenantEntityProjection(), ProjectionLifecycle.INLINE) }
        }
        val entityId = UUID.randomUUID()

        session.forTenant("red").events.startStream(UUID.randomUUID(), TenantEntityCreated(entityId, UUID.randomUUID()))
        session.forTenant("blue").events.startStream(UUID.randomUUID(), TenantEntityCreated(entityId, UUID.randomUUID()))
        session.saveChanges()

        for (tenant in listOf("red", "blue")) store.querySession(tenant).use {
            assertEquals(tenant, it.load(TenantEntity::class.java, entityId)!!.tenantId)
        }
        store.querySession().use { assertNull(it.load(TenantEntity::class.java, entityId)) }
    }
}
