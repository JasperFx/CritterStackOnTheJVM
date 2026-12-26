package net.jasperfx.projections;

/** How the batch of an {@link EventRange} is written. JasperFx's {@code BatchBehavior}. */
public enum BatchBehavior {
    /** The range is a stage of a composite projection, whose members share one batch. */
    COMPOSITE,
    /** The range has a batch of its own. The default. */
    INDIVIDUAL
}
