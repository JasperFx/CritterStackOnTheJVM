package net.jasperfx.projections;

/** A source that stands in for a projection the application wrote. JasperFx's {@code IProjectionWrapper}. */
public interface ProjectionWrapping {
    /** The projection the application wrote. */
    Object innerProjection();
}
