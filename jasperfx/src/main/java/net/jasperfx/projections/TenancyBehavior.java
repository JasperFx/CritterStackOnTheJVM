package net.jasperfx.projections;

/** Whether a projection's shards run across every tenant or one per tenant. JasperFx's {@code TenancyBehavior}. */
public enum TenancyBehavior {
    ACROSS_TENANTS,
    BY_TENANT
}
