package net.jasperfx.projections;

/**
 * An aggregate projection whose aggregate owns a natural key, so that a rebuild clears the key's lookup table
 * too. In JasperFx this is {@code IAggregateProjection.NaturalKeyDefinition} being set; the natural keys
 * themselves are a later node's, and a projection of that node implements this.
 */
public interface OwnsNaturalKey {
    /** The aggregate type that owns the natural key. */
    Class<?> naturalKeyAggregateType();
}
