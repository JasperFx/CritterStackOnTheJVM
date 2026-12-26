package net.jasperfx.projections;

/**
 * Something that may hold the caches of a projected document type: an earlier stage of a composite projection,
 * whose documents a later stage reads without loading them. The part of JasperFx's
 * {@code ISubscriptionExecution} that slicing reads ({@code TryGetAggregateCache}).
 */
public interface AggregateCacheSource {
    /** The caches of the document type, or null when this holds none. */
    <ID, S> AggregateCaching<ID, S> findAggregateCache(Class<S> documentType);
}
