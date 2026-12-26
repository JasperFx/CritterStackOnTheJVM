package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.EventProjection
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.DuplicateSubscriptionNamesException
import net.jasperfx.projections.Handles
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- Projection validation events and projections ----

data class ValidationTallied(val towerId: UUID, val departmentId: String)

class ValidationNote(var id: UUID = UUID(0L, 0L))

/** The document of `ProjectionSideEffectCompliance.cs`, which that suite's node will move to its own file. */
class ComplianceWatchtower {
    var id: UUID = UUID(0L, 0L)
    var name: String = ""
    var reliefs: Int = 0
    var audited: Boolean = false
}

/** Marten's `PriorMarkTallyProjection`: a single-stream projection. Its version and its mark are set where it is registered. */
@Handles(ValidationTallied::class)
class ValidationPriorMarkTowerProjection : SingleStreamProjection<ComplianceWatchtower, UUID, Any?>() {
    override fun evolve(snapshot: ComplianceWatchtower?, id: UUID, event: EventEnvelope<*>): ComplianceWatchtower =
        (snapshot ?: ComplianceWatchtower()).also { if (event.data() is ValidationTallied) it.reliefs++ }
}

/** Marten's `cannot_register_duplicate_projections_by_name.Projection1`. */
class ValidationSameNameProjection1 : EventProjection() {
    init {
        name("Same")
        create(ValidationTallied::class.java, ValidationNote::class.java) { ValidationNote(it.towerId) }
    }
}

/** Marten's `cannot_register_duplicate_projections_by_name.Projection2`. */
class ValidationSameNameProjection2 : EventProjection() {
    init {
        name("Same")
        create(ValidationTallied::class.java, ValidationNote::class.java) { ValidationNote(it.towerId) }
    }
}

/**
 * Projection registrations a store refuses when it is built, and the neighbouring ones it accepts (jasperfx#1472).
 * JasperFx.Events.ComplianceTests' `Suites/ProjectionValidationCompliance.cs` at JasperFx 3.35.0. Each fact builds a
 * store of its own. The facts that register a projection asynchronously wait for the daemon.
 */
class ProjectionValidationCompliance : OneOffConfigurationsContext("compliance_projection_validation") {
    private fun build(register: (StoreOptions.Builder) -> Unit) = storeOptions { options ->
        options.events { it.addEventType(ValidationTallied::class.java) }
        register(options)
    }

    // Marten: cannot_register_duplicate_projections_by_name.cannot_register_duplicate_projection_names
    @Test
    fun two_projections_with_one_name_are_refused() {
        assertThrows(DuplicateSubscriptionNamesException::class.java) {
            build { options ->
                options.projections {
                    it.add(ValidationSameNameProjection1(), ProjectionLifecycle.INLINE)
                    it.add(ValidationSameNameProjection2(), ProjectionLifecycle.INLINE)
                }
            }
        }
    }

    // Marten: refusing_subscribe_from_prior_version_mark.an_inline_aggregate_with_the_mark_is_accepted
    // ("The daemon never starts an inline projection, so the starting position is never read")
    @Test
    fun an_inline_aggregate_with_the_mark_is_accepted() {
        build { options ->
            options.projections {
                it.add(ValidationPriorMarkTowerProjection(), ProjectionLifecycle.INLINE) { source ->
                    source.name("ValidationPriorMarkTower")
                    source.version(2)
                    source.options().subscribeFromPriorVersionMark("towers-v2")
                }
            }
        }
    }
}
