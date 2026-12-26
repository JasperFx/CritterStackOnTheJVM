package net.jasperfx.marten.projections

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StorageOperations
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.UniqueIndex
import net.jasperfx.marten.compliance.AuditRecord
import net.jasperfx.marten.compliance.AuditRecordProjection
import net.jasperfx.marten.compliance.ComplianceDepartment
import net.jasperfx.marten.compliance.ComplianceDepartmentProjection
import net.jasperfx.marten.events.AEvent
import net.jasperfx.marten.events.AllSync
import net.jasperfx.marten.events.EventProjection
import net.jasperfx.marten.events.MyAggregate
import net.jasperfx.marten.events.ProjectionOperations
import net.jasperfx.marten.events.VersionedThing
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.Handles
import net.jasperfx.projections.InvalidProjectionException
import net.jasperfx.projections.JasperFxProjection
import net.jasperfx.projections.MultiStreamProjection
import net.jasperfx.projections.ProjectionBase
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionVersion
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.projections.ValidatedProjection
import net.jasperfx.projections.identity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** Marten's `ValidatingHandWrittenProjection`. */
class ValidatingHandWrittenProjection(val complaints: List<String> = listOf("this projection is misconfigured")) :
    JasperFxProjection, ValidatedProjection<StoreOptions> {
    var wasAsked = false
        private set

    override fun optionsType(): Class<StoreOptions> = StoreOptions::class.java
    override fun validateConfiguration(options: StoreOptions): List<String> { wasAsked = true; return complaints }
    override fun apply(operations: StorageOperations, events: List<EventEnvelope<*>>) {}
}

/** Marten's `when_registering_a_custom_projection_type.MyProjection`: a hand-written projection, with nothing but `apply`. */
class HandWrittenProjection : JasperFxProjection {
    val seen: MutableList<Any> = ArrayList()
    override fun apply(operations: StorageOperations, events: List<EventEnvelope<*>>) { for (e in events) seen.add(e.data()) }
}

/** Marten's `OtherAggregate`: version 3 of itself. */
@Aggregate
@ProjectionVersion(3)
class OtherAggregate {
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { aCount++ }
}

class DayTotal(var id: String = "", var total: Int = 0)

@Handles(AEvent::class)
class DayTotalByNumber : MultiStreamProjection<DayTotal, Int>() {
    init { identity<AEvent, Int> { 1 } }
    override fun evolve(snapshot: DayTotal?, id: Int, event: EventEnvelope<*>): DayTotal = snapshot ?: DayTotal()
}

@Handles(AEvent::class)
class DayTotalByKey : MultiStreamProjection<DayTotal, String>() {
    init { identity<AEvent, String> { "all" } }
    override fun evolve(snapshot: DayTotal?, id: String, event: EventEnvelope<*>): DayTotal = snapshot ?: DayTotal()
}

@Handles(AEvent::class)
class DayTotalWithNoRules : MultiStreamProjection<DayTotal, String>() {
    override fun evolve(snapshot: DayTotal?, id: String, event: EventEnvelope<*>): DayTotal = snapshot ?: DayTotal()
}

class AppliesNothing : SingleStreamProjection<MyAggregate, UUID, Any>()

/** Marten's `ProjectionConfiguredView` and `ProjectionWithConfiguredView`. */
class ProjectionConfiguredView {
    var id: String = ""
    @field:UniqueIndex var importantField: String = ""
}

class ProjectionWithConfiguredView : MultiStreamProjection<ProjectionConfiguredView, String>() {
    init { identity<AEvent, String> { "all" } }
    override fun evolve(snapshot: ProjectionConfiguredView?, id: String, event: EventEnvelope<*>): ProjectionConfiguredView = snapshot ?: ProjectionConfiguredView()
}

/**
 * What a store's options hold and refuse (#50): the registration and validation rules of Marten's `ProjectionOptions`
 * over JasperFx's `ProjectionGraph`. No database: the options are built and nothing is opened.
 */
class ProjectionRegistrationTests {
    private fun options(configure: (StoreOptions.Builder) -> Unit): StoreOptions =
        StoreOptions.builder(TestDataSource()).databaseSchemaName("projections_registration").also(configure).build()

    private fun errorMessageFor(configure: (StoreOptions.Builder) -> Unit): String =
        assertThrows(InvalidProjectionException::class.java) { options(configure) }.message!!

    // ---- Marten: hand_written_projection_validation

    @Test
    fun a_hand_written_projection_is_now_asked_to_validate() {
        val projection = ValidatingHandWrittenProjection()
        val message = errorMessageFor { options -> options.projections { it.addProjection(projection, ProjectionLifecycle.INLINE) } }
        assertTrue(message.contains("this projection is misconfigured"), message)
        assertTrue(projection.wasAsked)
    }

    @Test
    fun a_hand_written_projection_with_nothing_to_report_still_builds() {
        val projection = ValidatingHandWrittenProjection(emptyList())
        options { options -> options.projections { it.addProjection(projection, ProjectionLifecycle.INLINE) } }
        assertTrue(projection.wasAsked)
    }

    // ---- Marten: when_registering_a_custom_projection_type, which registers it Async; that lifecycle waits for the daemon

    private val custom = options { options ->
        options.projections {
            it.addProjection(HandWrittenProjection(), ProjectionLifecycle.INLINE, "NewProjection") { async -> async.batchSize(111) }
        }
    }.projections.tryFindProjection("NewProjection")

    @Test
    fun can_customize_the_projection_name() = assertEquals("NewProjection", custom!!.name())

    @Test
    fun can_customize_the_async_options() = assertEquals(111, custom!!.options().batchSize())

    @Test
    fun can_customize_the_projection_lifecycle() = assertEquals(ProjectionLifecycle.INLINE, custom!!.lifecycle())

    // ---- Marten: blue_green_deployment_of_aggregates, with the snapshots inline

    private fun aliasOf(options: StoreOptions, type: Class<*>): String = options.documentMappings.single { it.documentType == type }.alias

    @Test
    fun apply_the_version_suffix_to_table_alias_of_versioned_aggregate() {
        val options = options { options -> options.projections { it.add(AllSync(), ProjectionLifecycle.INLINE) { source -> source.version(2) } } }
        assertEquals("myaggregate_2", aliasOf(options, MyAggregate::class.java))
    }

    @Test
    fun apply_the_version_suffix_to_table_alias_when_version_attribute_is_on_snapshot_itself() {
        val options = options { options -> options.projections { it.snapshot(OtherAggregate::class.java, SnapshotLifecycle.INLINE) } }
        assertEquals("otheraggregate_3", aliasOf(options, OtherAggregate::class.java))
    }

    @Test
    fun apply_the_version_suffix_when_document_alias_is_set_via_fluent_api() {
        val options = options { options ->
            options.document(MyAggregate::class.java) { it.alias("custom_alias") }
            options.projections { it.add(AllSync(), ProjectionLifecycle.INLINE) { source -> source.version(2) } }
        }
        assertEquals("custom_alias_2", aliasOf(options, MyAggregate::class.java))
    }

    // ---- Marten: inline_aggregation_with_custom_projection_configuration

    @Test
    fun does_call_custom_projection_configuration() {
        var configured: ProjectionBase? = null
        val options = options { options ->
            options.projections { projections ->
                projections.snapshot(OtherAggregate::class.java, SnapshotLifecycle.INLINE) { assertNull(configured); it.name("Configured"); configured = it }
            }
        }
        assertSame(options.projections.tryFindProjection("Configured"), configured)
    }

    // ---- Marten: DocumentMappingTests; what `ConfigureMarten` says there an annotation says here

    @Test
    fun uses_ConfigureMarten_for_projection_view_type_registered_only_via_projection() {
        val options = options { options -> options.projections { it.add(ProjectionWithConfiguredView(), ProjectionLifecycle.INLINE) } }
        assertEquals(1, options.documentMappings.single { it.documentType == ProjectionConfiguredView::class.java }.indexDeclarations.size)
    }

    // ---- Marten: aggregation_projection_validation_rules (the id and tenancy rules of a snapshot are in
    // InlineSnapshotTests). `find_invalid_argument_type`, `missing_event_altogether`, `invalid_return_type` and
    // `marten_can_guess_the_event_based_on_what_is_left` look at the signatures of conventional methods by reflection,
    // which the KSP processor does at compile time here (jasperfx-ksp's own tests)

    @Test
    fun validation_errors_on_empty_aggregation() {
        val message = errorMessageFor { options -> options.projections { it.add(AppliesNothing(), ProjectionLifecycle.INLINE) } }
        assertTrue(message.contains("AppliesNothing"), message)
    }

    @Test
    fun happy_path_validation_for_aggregation() {
        options { options -> options.projections { it.add(AllSync(), ProjectionLifecycle.INLINE) } }
    }

    // ---- Marten's MultiStreamProjection.ValidateConfiguration

    @Test
    fun a_multi_stream_projections_identity_type_is_its_documents() {
        val message = errorMessageFor { options -> options.projections { it.add(DayTotalByNumber(), ProjectionLifecycle.INLINE) } }
        assertTrue(message.contains("Id type mismatch"), message)
        options { options -> options.projections { it.add(DayTotalByKey(), ProjectionLifecycle.INLINE) } }
    }

    @Test
    fun a_multi_stream_projection_that_respects_tenants_has_the_tenancy_of_the_events() {
        val message = errorMessageFor { options ->
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
            options.projections { it.add(DayTotalByKey(), ProjectionLifecycle.INLINE) }
        }
        assertTrue(message.contains("Tenancy storage style mismatch between the events"), message)
        options { options ->
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
            options.document(DayTotal::class.java) { it.multiTenanted() }
            options.projections { it.add(DayTotalByKey(), ProjectionLifecycle.INLINE) }
        }
        options { options ->
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
            options.projections {
                it.add(DayTotalByKey().also { p -> p.tenancyGrouping(net.jasperfx.events.grouping.TenancyGrouping.ACROSS_TENANTS) }, ProjectionLifecycle.INLINE)
            }
        }
    }

    @Test
    fun a_multi_stream_projection_with_no_grouping_rule_is_refused_where_it_is_registered() {
        assertThrows(InvalidProjectionException::class.java) {
            options { options -> options.projections { it.add(DayTotalWithNoRules(), ProjectionLifecycle.INLINE) } }
        }
    }

    // ---- the graph

    @Test
    fun every_kind_of_projection_is_a_source_of_the_stores_graph() {
        val handWritten = HandWrittenProjection()
        val projections = options { options ->
            options.projections {
                it.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE)
                it.add(ComplianceDepartmentProjection(), ProjectionLifecycle.INLINE)
                it.add(AuditRecordProjection(), ProjectionLifecycle.INLINE)
                it.addProjection(handWritten, ProjectionLifecycle.INLINE)
                it.liveStreamAggregation(OtherAggregate::class.java)
            }
        }.projections

        assertEquals(5, projections.all().size)
        assertEquals(4, projections.inline.size)
        // what each publishes: the JVM's half of the shared facts `usage_reports_…`, which ask a store to describe itself
        assertEquals(listOf(VersionedThing::class.java, ComplianceDepartment::class.java, AuditRecord::class.java),
            projections.inline.flatMap { it.publishedTypes() })
        assertNotNull(projections.tryFindProjection("VersionedThing"))
        assertNotNull(projections.tryFindProjection("ComplianceDepartment"))
        assertNotNull(projections.tryFindProjection(AuditRecordProjection::class.java.canonicalName))
        assertTrue(projections.aggregateTypes.containsAll(listOf(VersionedThing::class.java, ComplianceDepartment::class.java, OtherAggregate::class.java)))
    }

    @Test
    fun the_document_of_an_aggregation_has_numeric_revisions_and_what_an_event_projection_stores_is_an_ordinary_document() {
        val options = options { options ->
            options.projections {
                it.add(ComplianceDepartmentProjection(), ProjectionLifecycle.INLINE)
                it.add(AuditRecordProjection(), ProjectionLifecycle.INLINE)
            }
        }
        assertTrue(options.documentMappings.single { it.documentType == ComplianceDepartment::class.java }.useNumericRevisions)
        assertFalse(options.documentMappings.single { it.documentType == AuditRecord::class.java }.useNumericRevisions)
    }

    @Test
    fun the_projections_of_built_options_are_fixed() {
        val projections = options { }.projections
        assertThrows(UnsupportedOperationException::class.java) { projections.add(ComplianceDepartmentProjection(), ProjectionLifecycle.INLINE) }
    }

    @Test
    fun the_asynchronous_lifecycle_is_refused_for_every_kind() {
        val kinds: List<(net.jasperfx.marten.ProjectionOptions.Builder) -> Unit> = listOf(
            { it.add(ComplianceDepartmentProjection(), ProjectionLifecycle.ASYNC) },
            { it.add(AuditRecordProjection(), ProjectionLifecycle.ASYNC) },
            { it.addProjection(HandWrittenProjection(), ProjectionLifecycle.ASYNC) },
        )
        for (register in kinds) {
            val e = assertThrows(IllegalArgumentException::class.java) { options { options -> options.projections { register(it) } } }
            assertTrue(e.message!!.contains("asynchronous projections are not built yet"), e.message)
        }
    }

    // Marten: Bug_5192_event_projection_with_injected_dependencies. The generated constructor it is about does not exist
    // here; that a dependency of the constructor changes nothing is the part that holds
    @Test
    fun the_store_provisions_storage_for_the_discovered_published_types() {
        class Injected(private val log: (String) -> Unit) : EventProjection() {
            init { registerPublishedType(AuditRecord::class.java); registerPublishedType(DayTotal::class.java) }
            override fun apply(operations: ProjectionOperations, event: EventEnvelope<*>) = log(event.eventTypeName())
        }
        val options = options { options -> options.projections { it.add(Injected { }, ProjectionLifecycle.INLINE) } }
        assertTrue(options.projections.allPublishedTypes().containsAll(listOf(AuditRecord::class.java, DayTotal::class.java)))
        assertTrue(options.documentMappings.map { it.documentType }.containsAll(listOf(AuditRecord::class.java, DayTotal::class.java)))
    }
}
