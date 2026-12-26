package net.jasperfx.marten.events

import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.grouping.TenancyGrouping
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.storage.DocumentMembers
import net.jasperfx.projections.MultiStreamProjection
import net.jasperfx.projections.ProjectionLifecycle

/**
 * Marten's `MultiStreamProjection.ValidateConfiguration` (#50). JasperFx's class is the one an application extends
 * here, and it knows no store, so the store asks these questions about it.
 */
internal object MultiStreamValidation {
    fun validate(projection: MultiStreamProjection<*, *>, options: StoreOptions): List<String> {
        val document = projection.aggregateType()
        // nothing stores the document of a projection that is only aggregated live
        val mapping = options.documentMappings.firstOrNull { it.documentType == document } ?: return emptyList()
        val broken = ArrayList<String>(2)
        if (DocumentMembers.box(mapping.idType) != DocumentMembers.box(projection.identityType())) broken.add(
            "Id type mismatch. The projection identity type is ${projection.identityType().name}, but the aggregate document " +
                "${document.name} id type is ${mapping.idType.simpleName}")
        val events: TenancyStyle = options.events.tenancyStyle
        if (projection.lifecycle() != ProjectionLifecycle.LIVE && events != mapping.tenancyStyle &&
            projection.tenancyGrouping() == TenancyGrouping.RESPECT_TENANT
        ) broken.add(
            "Tenancy storage style mismatch between the events ($events) and the aggregate type ${document.name} (${mapping.tenancyStyle}) " +
                "but the tenancy grouping is ${TenancyGrouping.RESPECT_TENANT}. Set to ${TenancyGrouping.ACROSS_TENANTS} to explicitly enable " +
                "the grouping across tenants")
        // Marten's last check (a soft-deleted document built by conventional methods) has nothing to look at: a
        // multi-stream projection is written explicitly here
        return broken
    }
}
