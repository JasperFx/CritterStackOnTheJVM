package net.jasperfx.projections;

/** Something that builds the aggregator of a document type. JasperFx's {@code IAggregatorSource}. */
public interface AggregatorSource {
    Class<?> aggregateType();

    <S, ID> Aggregator<S, ID> build(Class<S> aggregateType, Class<ID> identityType);
}
