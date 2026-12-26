package net.jasperfx.projections;

/**
 * A session that can hand out a session of another tenant, so that a grouper reads a tenant's documents while
 * it groups that tenant's events. JasperFx's {@code ITenantedQuerySession<TQuerySession>}.
 */
public interface TenantedProjectionSession extends ProjectionSession {
    ProjectionSession forTenant(String tenantId);
}
