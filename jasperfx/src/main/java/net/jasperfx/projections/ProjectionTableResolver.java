package net.jasperfx.projections;

/**
 * The store's half of {@link ProjectionTeardownPlan#resolveTables}: where the things a plan can only name by
 * class are kept. JasperFx's {@code IProjectionTableResolver}. Both members are required, so that a store cannot
 * leave a category out by not looking at it.
 */
public interface ProjectionTableResolver {
    /**
     * The table holding documents of the type, or null when the store does not own them. A store whose
     * external provider registers the table it writes returns that table.
     */
    String documentTableFor(Class<?> documentType);

    /** The natural key lookup table of the aggregate type. */
    String naturalKeyTableFor(Class<?> aggregateType);
}
