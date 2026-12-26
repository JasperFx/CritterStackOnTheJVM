package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.Handles
import net.jasperfx.projections.MultiStreamProjection
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.fanOut
import net.jasperfx.projections.identities
import net.jasperfx.projections.identity
import net.jasperfx.projections.identityFromEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import java.util.UUID

// ---- Multi-stream projection events and aggregate ----

data class EmployeeHired(val department: String, val name: String)

data class EmployeeDeparted(val department: String, val name: String)

/** Carries several identities in one event, for `identities`. */
data class DepartmentsAudited(val departments: List<String>)

/**
 * The child item a [TeamOnboarded] fans out into. It carries no identity of its own on purpose: a fanned-out child is
 * applied within the slice its parent was grouped into.
 */
data class TeamMemberOnboarded(val name: String)

data class TeamOnboarded(val department: String, val members: List<TeamMemberOnboarded>)

class ComplianceDepartment {
    var id: String = ""
    var headCount: Int = 0
    var names: MutableList<String> = ArrayList()
    var auditCount: Int = 0
}

/**
 * The multi-stream projection under compliance. Every grouping construct it uses (`identity`, `identities`, `fanOut`)
 * is declared on the shared `MultiStreamProjection`. The events are applied by an explicit `evolve`: the JVM has no
 * conventional methods on a multi-stream projection.
 */
@Handles(EmployeeHired::class, EmployeeDeparted::class, DepartmentsAudited::class, TeamMemberOnboarded::class)
class ComplianceDepartmentProjection : MultiStreamProjection<ComplianceDepartment, String>() {
    init {
        identity<EmployeeHired, String> { it.department }
        identity<EmployeeDeparted, String> { it.department }
        identities<DepartmentsAudited, String> { it.departments }

        // One event explodes into a child per member. Grouping comes from the parent -- the child is
        // applied inside whatever slice TeamOnboarded landed in -- so the child needs no identity.
        identity<TeamOnboarded, String> { it.department }
        fanOut<TeamOnboarded, TeamMemberOnboarded> { it.members }
    }

    override fun evolve(snapshot: ComplianceDepartment?, id: String, event: EventEnvelope<*>): ComplianceDepartment {
        val doc = snapshot ?: ComplianceDepartment()
        when (val e = event.data()) {
            is EmployeeHired -> { doc.headCount++; doc.names.add(e.name) }
            is EmployeeDeparted -> { doc.headCount--; doc.names.remove(e.name) }
            is DepartmentsAudited -> doc.auditCount++
            is TeamMemberOnboarded -> { doc.headCount++; doc.names.add(e.name) }
        }
        return doc
    }
}

/**
 * jasperfx#1472: every hire and departure, from every stream, onto one document, recording the order it folded them
 * in. Marten's `global_document_projection` and the `OneIdentityRulePerEventType` projection of
 * `inline_and_async_multi_stream_projections_fold_one_save_in_the_same_order`.
 */
@Handles(EmployeeHired::class, EmployeeDeparted::class)
class ComplianceDepartmentLedgerProjection : MultiStreamProjection<ComplianceDepartment, String>() {
    init {
        identity<EmployeeHired, String> { ledgerFor(runOf(it.department)) }
        identity<EmployeeDeparted, String> { ledgerFor(runOf(it.department)) }
    }

    override fun evolve(snapshot: ComplianceDepartment?, id: String, event: EventEnvelope<*>): ComplianceDepartment {
        val doc = snapshot ?: ComplianceDepartment()
        when (val e = event.data()) {
            is EmployeeHired -> { doc.headCount++; doc.names.add("+" + e.name) }
            is EmployeeDeparted -> { doc.headCount--; doc.names.add("-" + e.name) }
        }
        return doc
    }

    companion object {
        /**
         * Every department named `{run}/{name}` folds into the ledger of its run, so each fact gets a ledger of its
         * own while still folding many departments and streams into one document.
         */
        fun runOf(department: String): String = department.substringBefore('/')

        fun ledgerFor(run: String): String = "ledger-$run"
    }
}

/**
 * jasperfx#1472: an identity taken from the event envelope rather than the body. Marten's
 * `Bug_2883_ievent_not_working_as_identity_source`, which groups by the day of the event's timestamp.
 */
@Handles(EmployeeHired::class, EmployeeDeparted::class)
class ComplianceHiresByDayProjection : MultiStreamProjection<ComplianceDepartment, String>() {
    init {
        identityFromEvent<EmployeeHired, String> { dayOf(it, it.data().department) }
        identityFromEvent<EmployeeDeparted, String> { dayOf(it, it.data().department) }
    }

    override fun evolve(snapshot: ComplianceDepartment?, id: String, event: EventEnvelope<*>): ComplianceDepartment {
        val doc = snapshot ?: ComplianceDepartment()
        when (event.data()) {
            is EmployeeHired -> doc.headCount++
            is EmployeeDeparted -> doc.headCount--
        }
        return doc
    }

    companion object {
        fun dayOf(e: EventEnvelope<*>, department: String): String =
            "day-" + e.timestamp().atOffset(ZoneOffset.UTC).toLocalDate() + "-" + ComplianceDepartmentLedgerProjection.runOf(department)
    }
}

/**
 * Multi-stream projections: the grouping half of the projection model, where a projection decides which aggregate each
 * event belongs to rather than inheriting that from the stream. JasperFx.Events.ComplianceTests'
 * `Suites/MultiStreamProjectionCompliance.cs` at JasperFx 3.35.0.
 *
 * Grouping is asserted through the *persisted* document, never by folding the events again, so a projection that
 * sliced correctly but never wrote fails. The facts on the asynchronous lifecycle and on a rebuild wait for the
 * daemon; the inline halves of the two that are half inline are Marten's
 * `inline_and_async_multi_stream_projections_fold_one_save_in_the_same_order`, in `InlineMultiStreamProjectionTests`.
 */
class MultiStreamProjectionCompliance : EventStoreComplianceSuite<ComplianceMultiStreamFixture>(ComplianceMultiStreamFixture::class.java) {
    /** Departments are suffixed per test so sibling tests sharing the schema cannot collide. */
    private fun department(name: String): String = "$name-${UUID.randomUUID()}"

    private fun append(vararg events: Any) {
        openSession().use { session ->
            session.events.startStream(UUID.randomUUID(), *events)
            session.saveChanges()
        }
    }

    private fun departmentOf(id: String): ComplianceDepartment? = openSession().use { it.load(ComplianceDepartment::class.java, id) }

    @Test
    fun events_from_separate_streams_land_on_one_aggregate() {
        val dept = department("engineering")

        // Three separate streams, one aggregate -- the whole point of a multi-stream projection.
        append(EmployeeHired(dept, "Ada"))
        append(EmployeeHired(dept, "Grace"))
        append(EmployeeHired(dept, "Edsger"))

        val doc = shouldNotBeNull(departmentOf(dept))
        assertEquals(dept, doc.id)
        assertEquals(3, doc.headCount)
        assertEquals(listOf("Ada", "Edsger", "Grace"), doc.names.sorted())
    }

    @Test
    fun events_within_one_stream_are_grouped_by_their_identity() {
        val left = department("sales")
        val right = department("support")

        // A single stream carrying events for two different aggregates.
        append(EmployeeHired(left, "Ada"), EmployeeHired(right, "Grace"), EmployeeHired(left, "Edsger"))

        assertEquals(2, departmentOf(left)!!.headCount)
        assertEquals(1, departmentOf(right)!!.headCount)
    }

    @Test
    fun separate_identities_stay_independent() {
        val left = department("alpha")
        val right = department("beta")

        append(EmployeeHired(left, "Ada"), EmployeeHired(right, "Grace"))
        append(EmployeeDeparted(left, "Ada"))

        assertEquals(0, departmentOf(left)!!.headCount)

        val other = departmentOf(right)!!
        assertEquals(1, other.headCount)
        assertEquals(listOf("Grace"), other.names)
    }

    @Test
    fun an_event_can_update_an_aggregate_built_by_an_earlier_commit() {
        val dept = department("platform")

        append(EmployeeHired(dept, "Ada"), EmployeeHired(dept, "Grace"))
        append(EmployeeDeparted(dept, "Ada"))

        val doc = departmentOf(dept)!!
        assertEquals(1, doc.headCount)
        assertEquals(listOf("Grace"), doc.names)
    }

    @Test
    fun one_event_reaches_every_identity_it_names() {
        val left = department("finance")
        val right = department("legal")

        append(EmployeeHired(left, "Ada"), EmployeeHired(right, "Grace"))

        // identities -- a single event applied to two different aggregates.
        append(DepartmentsAudited(listOf(left, right)))

        assertEquals(1, departmentOf(left)!!.auditCount)
        assertEquals(1, departmentOf(right)!!.auditCount)
    }

    @Test
    fun a_fanned_out_event_applies_each_child_inside_its_parents_identity() {
        val left = department("research")
        val right = department("design")

        // One event per department, each exploding into a child per member. Each child is applied
        // as if it were its own event, but inside the slice its parent was grouped into.
        append(
            TeamOnboarded(left, listOf(TeamMemberOnboarded("Ada"), TeamMemberOnboarded("Grace"))),
            TeamOnboarded(right, listOf(TeamMemberOnboarded("Edsger"))),
        )

        val first = shouldNotBeNull(departmentOf(left))
        assertEquals(2, first.headCount)
        assertEquals(listOf("Ada", "Grace"), first.names.sorted())

        val second = shouldNotBeNull(departmentOf(right))
        assertEquals(1, second.headCount)
        assertEquals(listOf("Edsger"), second.names)
    }

    @Test
    fun a_fanned_out_child_composes_with_ordinary_events_on_the_same_aggregate() {
        val dept = department("mixed")

        append(EmployeeHired(dept, "Ada"))
        append(TeamOnboarded(dept, listOf(TeamMemberOnboarded("Grace"))))
        append(EmployeeDeparted(dept, "Ada"))

        val doc = shouldNotBeNull(departmentOf(dept))
        assertEquals(1, doc.headCount)
        assertEquals(listOf("Grace"), doc.names)
    }

    @Test
    fun an_identity_that_no_event_names_has_no_aggregate() {
        append(EmployeeHired(department("ops"), "Ada"))

        assertNull(departmentOf(department("never-referenced")))
    }

    // ---- One document from many streams (jasperfx#1472)

    /** Marten's `global_document_projection`: events from many streams and many saves fold into one document. */
    @Test
    fun events_from_every_stream_fold_into_one_global_document(ledgers: ComplianceMultiStreamLedgerFixture) {
        use(ledgers)

        val run = UUID.randomUUID().toString()
        append(EmployeeHired("$run/eng", "Ada"))
        append(EmployeeHired("$run/ops", "Grace"), EmployeeHired("$run/eng", "Edsger"))
        append(EmployeeDeparted("$run/eng", "Ada"))

        val ledger = shouldNotBeNull(departmentOf(ComplianceDepartmentLedgerProjection.ledgerFor(run)))
        assertEquals(2, ledger.headCount)
        assertEquals(listOf("+Ada", "+Grace", "+Edsger", "-Ada"), ledger.names)
    }

    /**
     * Marten's `Bug_2883_ievent_not_working_as_identity_source.CanUseIEventAsSourceForIdentity`: an identity read off
     * the envelope groups events from many streams.
     */
    @Test
    fun an_identity_can_be_read_off_the_event_envelope(byDay: ComplianceMultiStreamByDayFixture) {
        use(byDay)

        val run = UUID.randomUUID().toString()
        val streams = ArrayList<UUID>()
        for (i in 0 until 15) {
            val streamId = UUID.randomUUID()
            streams.add(streamId)
            openSession().use { session ->
                session.events.startStream(streamId, if (i < 10) EmployeeHired("$run/eng", "hire-$i") else EmployeeDeparted("$run/eng", "hire-$i"))
                session.saveChanges()
            }
        }

        // Whatever day the events were stamped with: read the keys back from the events themselves, so the fact
        // does not fail when it straddles midnight.
        val query = openSession()
        val all = streams.flatMap { query.events.fetchStream(it) }
        fun List<EventEnvelope<*>>.balance() = count { it.data() is EmployeeHired } - count { it.data() is EmployeeDeparted }

        val days = all.groupBy { ComplianceHiresByDayProjection.dayOf(it, "$run/eng") }
        assertFalse(days.isEmpty())
        for ((key, events) in days) {
            val doc = shouldNotBeNull(query.load(ComplianceDepartment::class.java, key))
            assertEquals(events.balance(), doc.headCount)
        }
        assertEquals(5, days.values.sumOf { it.balance() })
    }
}

private val multiStreamEventTypes: List<Class<*>> =
    listOf(EmployeeHired::class.java, EmployeeDeparted::class.java, DepartmentsAudited::class.java)

/** `MultiStreamProjectionCompliance`'s own configuration: the schema `compliance_multi_stream`. */
class ComplianceMultiStreamFixture : StoreFixture("compliance_multi_stream") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(multiStreamEventTypes + TeamOnboarded::class.java) }
        options.projections { it.add(ComplianceDepartmentProjection(), ProjectionLifecycle.INLINE) }
    }
}

/** The one global document (jasperfx#1472): the schema `compliance_multi_stream_ledger`. */
class ComplianceMultiStreamLedgerFixture : StoreFixture("compliance_multi_stream_ledger") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(multiStreamEventTypes) }
        options.projections { it.add(ComplianceDepartmentLedgerProjection(), ProjectionLifecycle.INLINE) }
    }
}

/** The identity read off the envelope (jasperfx#1472): the schema `compliance_multi_stream_by_day`. */
class ComplianceMultiStreamByDayFixture : StoreFixture("compliance_multi_stream_by_day") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(multiStreamEventTypes) }
        options.projections { it.add(ComplianceHiresByDayProjection(), ProjectionLifecycle.INLINE) }
    }
}
