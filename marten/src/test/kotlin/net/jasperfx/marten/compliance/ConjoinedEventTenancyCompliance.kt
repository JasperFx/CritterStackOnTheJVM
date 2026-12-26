package net.jasperfx.marten.compliance

import net.jasperfx.events.EventQuery
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.compliance.fixture.ComplianceConjoinedFixture
import net.jasperfx.marten.compliance.fixture.ComplianceConjoinedMultiStreamFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- Conjoined tenancy events and aggregate ----

data class ConsignmentBooked(val destination: String)

data class ConsignmentScanned(val location: String)

/** C#'s record with no members. */
class ConsignmentDelivered {
    override fun equals(other: Any?): Boolean = other is ConsignmentDelivered

    override fun hashCode(): Int = 1
}

class ComplianceConsignment {
    var id: UUID = UUID(0L, 0L)
    var destination: String = ""
    var scanCount: Int = 0
    var delivered: Boolean = false

    fun apply(@Suppress("UNUSED_PARAMETER") e: ConsignmentScanned) { scanCount++ }

    fun apply(@Suppress("UNUSED_PARAMETER") e: ConsignmentDelivered) { delivered = true }

    companion object {
        @JvmStatic
        fun create(e: ConsignmentBooked): ComplianceConsignment = ComplianceConsignment().apply { destination = e.destination }
    }
}

/**
 * Conjoined event tenancy: one database, many tenants, with every stream and event scoped to a tenant id. JasperFx.Events
 * ComplianceTests' `Suites/ConjoinedEventTenancyCompliance.cs` at JasperFx 3.35.0.
 *
 * The property under test is isolation, and its failure is silent and asymmetric: a store that leaks across tenants
 * still answers correctly for the tenant that owns the data, and only misbehaves for the other one. So every test
 * checks both directions, what a tenant can see and what it must not. The suite reuses one stream id across two
 * tenants on purpose: under conjoined tenancy the identity of a stream is (tenant, id), not the id alone.
 *
 * C#'s `OpenReadOnlyEventStore(tenantId)` is a query session of the tenant here, and the reader with no tenant one that
 * may use any tenant, as in `EventQueryCompliance`. The suite's asynchronous snapshot, its string-keyed store, its
 * store without a default tenant and its outbox belong to facts of later nodes, and are not configured.
 */
class ConjoinedEventTenancyCompliance : EventStoreComplianceSuite<ComplianceConjoinedFixture>(ComplianceConjoinedFixture::class.java) {
    private companion object {
        const val TENANT_A = "acme"
        const val TENANT_B = "globex"
    }

    /** C#'s `openForTenantAsync`: a session bound to one tenant. */
    private fun openForTenant(tenantId: String): DocumentSession = resources.add(store.lightweightSession(tenantId))

    private fun append(tenantId: String, streamId: UUID, vararg events: Any) {
        openForTenant(tenantId).use { session ->
            session.events.startStream(ComplianceConsignment::class.java, streamId, *events)
            session.saveChanges()
        }
    }

    @Test
    fun events_appended_for_one_tenant_are_not_visible_to_another() {
        val streamId = UUID.randomUUID()

        append(TENANT_A, streamId, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))

        assertTrue(openForTenant(TENANT_B).events.fetchStream(streamId).isEmpty())
    }

    @Test
    fun a_tenant_sees_its_own_events() {
        val streamId = UUID.randomUUID()

        append(TENANT_A, streamId, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))

        val events = openForTenant(TENANT_A).events.fetchStream(streamId)
        assertEquals(2, events.size)
        assertTrue(events[0].data() is ConsignmentBooked)
        assertTrue(events[1].data() is ConsignmentScanned)
    }

    /** Under conjoined tenancy a stream's identity is (tenant, id), not id alone. */
    @Test
    fun the_same_stream_id_lives_independently_in_two_tenants() {
        val streamId = UUID.randomUUID()

        append(TENANT_A, streamId, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))
        append(TENANT_B, streamId, ConsignmentBooked("Lisbon"))

        val events = openForTenant(TENANT_A).events.fetchStream(streamId)
        assertEquals(2, events.size)
        assertEquals("Boston", (events[0].data() as ConsignmentBooked).destination)

        val others = openForTenant(TENANT_B).events.fetchStream(streamId)
        assertEquals(1, others.size)
        assertEquals("Lisbon", (others[0].data() as ConsignmentBooked).destination)
    }

    /**
     * Two tenants starting a stream with the same id in ONE save get two streams (polecat#905). The unit of work
     * finds a pending stream by id, so it has to find it by (tenant, id): matched on the id alone, the second
     * tenant's events land in the first tenant's stream, a data-isolation failure that throws nothing.
     */
    @Test
    fun two_tenants_starting_one_stream_id_in_a_single_save_get_two_streams() {
        val streamId = UUID.randomUUID()

        openForTenant(TENANT_A).use { session ->
            session.forTenant(TENANT_A).events
                .startStream(ComplianceConsignment::class.java, streamId, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))
            session.forTenant(TENANT_B).events.startStream(ComplianceConsignment::class.java, streamId, ConsignmentBooked("Lisbon"))

            session.saveChanges()
        }

        val events = openForTenant(TENANT_A).events.fetchStream(streamId)
        assertEquals(2, events.size)
        assertEquals("Boston", (events[0].data() as ConsignmentBooked).destination)
        assertEquals(listOf(1L, 2L), events.map { it.version() })

        val others = openForTenant(TENANT_B).events.fetchStream(streamId)
        assertEquals(1, others.size)
        assertEquals("Lisbon", (others[0].data() as ConsignmentBooked).destination)
        assertEquals(1L, others[0].version())
    }

    @Test
    fun stream_state_is_scoped_to_the_tenant() {
        val streamId = UUID.randomUUID()

        append(TENANT_A, streamId, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"), ConsignmentScanned("Hub"))
        append(TENANT_B, streamId, ConsignmentBooked("Lisbon"))

        assertEquals(3L, shouldNotBeNull(openForTenant(TENANT_A).events.fetchStreamState(streamId)).version())
        assertEquals(1L, shouldNotBeNull(openForTenant(TENANT_B).events.fetchStreamState(streamId)).version())
    }

    @Test
    fun stream_state_is_null_for_a_tenant_that_has_no_such_stream() {
        val streamId = UUID.randomUUID()

        append(TENANT_A, streamId, ConsignmentBooked("Boston"))

        assertNull(openForTenant(TENANT_B).events.fetchStreamState(streamId))
    }

    @Test
    fun every_event_is_stamped_with_its_tenant() {
        val streamId = UUID.randomUUID()

        append(TENANT_A, streamId, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))

        val events = openForTenant(TENANT_A).events.fetchStream(streamId)
        assertEquals(listOf(TENANT_A, TENANT_A), events.map { it.tenantId() })
    }

    @Test
    fun live_aggregation_is_scoped_to_the_tenant() {
        val streamId = UUID.randomUUID()

        append(TENANT_A, streamId, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"), ConsignmentScanned("Hub"), ConsignmentDelivered())
        append(TENANT_B, streamId, ConsignmentBooked("Lisbon"))

        val consignment = shouldNotBeNull(openForTenant(TENANT_A).events.aggregateStream(ComplianceConsignment::class.java, streamId))
        assertEquals("Boston", consignment.destination)
        assertEquals(2, consignment.scanCount)
        assertTrue(consignment.delivered)

        val other = shouldNotBeNull(openForTenant(TENANT_B).events.aggregateStream(ComplianceConsignment::class.java, streamId))
        assertEquals("Lisbon", other.destination)
        assertEquals(0, other.scanCount)
        assertFalse(other.delivered)
    }

    @Test
    fun appending_to_one_tenant_does_not_move_another_tenants_version() {
        val streamId = UUID.randomUUID()

        append(TENANT_A, streamId, ConsignmentBooked("Boston"))
        append(TENANT_B, streamId, ConsignmentBooked("Lisbon"))

        openForTenant(TENANT_A).use { a ->
            a.events.append(streamId, ConsignmentScanned("Depot"), ConsignmentScanned("Hub"))
            a.saveChanges()
        }

        assertEquals(1L, shouldNotBeNull(openForTenant(TENANT_B).events.fetchStreamState(streamId)).version())
    }

    /** The tenant filter of an [EventQuery], from a reader that names no tenant of its own (jasperfx#737). */
    @Test
    fun query_events_filtered_by_tenant_id() {
        append(TENANT_A, UUID.randomUUID(), ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))
        append(TENANT_B, UUID.randomUUID(), ConsignmentBooked("Lisbon"))

        val readOnly = openSession()

        val result = readOnly.events.queryEvents(EventQuery.builder().tenantId(TENANT_A).pageSize(1000).build())

        // Both directions, as everywhere in this suite: tenant A's events are all there, and tenant B's event is not.
        assertEquals(2L, result.totalCount())
        assertEquals(2, result.events().size)
        assertTrue(result.events().all { it.tenantId() == TENANT_A })

        val other = readOnly.events.queryEvents(EventQuery.builder().tenantId(TENANT_B).pageSize(1000).build())

        assertEquals(1L, other.totalCount())
        assertEquals(TENANT_B, other.events().single().tenantId())
        assertEquals("Lisbon", (other.events().single().data() as ConsignmentBooked).destination)
    }

    /**
     * The tenant filter AND-composes with the other filters rather than replacing them. Decoys in both directions:
     * the matching tenant holds a non-matching event type, and the other tenant holds a matching one, so dropping
     * either filter changes the answer.
     */
    @Test
    fun query_events_composes_the_tenant_filter_with_other_filters() {
        append(TENANT_A, UUID.randomUUID(), ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))
        append(TENANT_A, UUID.randomUUID(), ConsignmentBooked("Chicago"))
        append(TENANT_B, UUID.randomUUID(), ConsignmentBooked("Lisbon"))

        val booked = store.events.registry.eventMappingFor(ConsignmentBooked::class.java).eventTypeName()
        val result = openSession().events.queryEvents(EventQuery.builder().tenantId(TENANT_A).eventTypeName(booked).pageSize(1000).build())

        assertEquals(2L, result.totalCount())
        assertTrue(result.events().all { it.tenantId() == TENANT_A })
        assertEquals(listOf("Boston", "Chicago"), result.events().map { (it.data() as ConsignmentBooked).destination }.sorted())
    }

    /**
     * A reader opened in one tenant's scope answers for that tenant (jasperfx#885): the same call answers
     * differently depending only on which tenant the reader was opened for.
     */
    @Test
    fun read_only_event_store_opened_for_a_tenant_scopes_the_tenant_less_reads() {
        val shared = UUID.randomUUID()

        append(TENANT_A, shared, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))
        append(TENANT_B, shared, ConsignmentBooked("Lisbon"))

        val forA = resources.add(store.querySession(TENANT_A))
        assertEquals(2L, shouldNotBeNull(forA.events.fetchStreamState(shared)).version())
        assertEquals(2, forA.events.fetchStream(shared).size)

        // Both directions: tenant B's reader must see only its own single event on the same stream id.
        val forB = resources.add(store.querySession(TENANT_B))
        assertEquals(1L, shouldNotBeNull(forB.events.fetchStreamState(shared)).version())
        assertEquals("Lisbon", (forB.events.fetchStream(shared).single().data() as ConsignmentBooked).destination)
    }

    /** A stream started for an aggregate through a tenant's session records its aggregate type. */
    @Test
    fun a_tenant_stream_started_for_an_aggregate_records_its_aggregate_type() {
        val streamId = UUID.randomUUID()
        append(TENANT_A, streamId, ConsignmentBooked("Boston"), ConsignmentScanned("Depot"))

        val state = shouldNotBeNull(openForTenant(TENANT_A).events.fetchStreamState(streamId))
        assertEquals(ComplianceConsignment::class.java, state.aggregateType())
    }

    /** The same, through a session switched to the tenant (Marten's `theSession.ForTenant("one")`). */
    @Test
    fun a_stream_started_through_a_session_switched_to_a_tenant_records_its_aggregate_type() {
        val streamId = UUID.randomUUID()

        openSession().use { session ->
            session.forTenant(TENANT_A).events.startStream(ComplianceConsignment::class.java, streamId, ConsignmentBooked("Boston"))
            session.saveChanges()
        }

        val state = shouldNotBeNull(openForTenant(TENANT_A).events.fetchStreamState(streamId))
        assertEquals(ComplianceConsignment::class.java, state.aggregateType())
    }

    /**
     * Marten's `Bug_3946_tenancy_with_for_tenant_and_projection_issues` (without the rebuild) and
     * `ConjoinedTenancyProjectionsTests`: an inline multi-stream projection over one tenant's events writes that
     * tenant's document, and the same identity in another tenant is a separate document. C# configures a store of its
     * own for it, and so does the JVM.
     */
    @Test
    fun an_inline_multi_stream_projection_writes_each_tenants_document_into_that_tenant(multiStreamConfiguration: ComplianceConjoinedMultiStreamFixture) {
        val multiStream = multiStreamConfiguration.store

        fun hire(tenantId: String, vararg events: Any) = multiStream.lightweightSession(tenantId).use { session ->
            session.events.startStream(UUID.randomUUID(), *events)
            session.saveChanges()
        }

        val dept = "eng-" + UUID.randomUUID().toString().replace("-", "")
        hire(TENANT_A, EmployeeHired(dept, "Ada"))
        hire(TENANT_A, EmployeeHired(dept, "Grace"))
        hire(TENANT_B, EmployeeHired(dept, "Edsger"))

        multiStream.querySession(TENANT_A).use { a ->
            val doc = shouldNotBeNull(a.load(ComplianceDepartment::class.java, dept))
            assertEquals(2, doc.headCount)
            assertEquals(listOf("Ada", "Grace"), doc.names.sorted())
        }
        multiStream.querySession(TENANT_B).use { b ->
            val other = shouldNotBeNull(b.load(ComplianceDepartment::class.java, dept))
            assertEquals(1, other.headCount)
            assertEquals(listOf("Edsger"), other.names)
        }
    }
}
