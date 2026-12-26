package net.jasperfx.projections;

/** The caches of one projected document type, one per tenant. JasperFx's {@code IAggregateCaching}. */
public interface AggregateCaching<ID, S> {
    AggregateCache<ID, S> cacheFor(String tenantId);
}
