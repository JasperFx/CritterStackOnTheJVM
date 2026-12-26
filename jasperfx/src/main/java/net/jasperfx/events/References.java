package net.jasperfx.events;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Synthetic event data that hands a projection an entity its events refer to, so that its {@code evolve} reads
 * the entity from the slice instead of loading it. An enrichment step adds one to a slice
 * ({@link EventSlice#reference}). JasperFx's {@code References<T>}.
 *
 * <p>.NET finds a reference by its closed generic type. Type arguments are erased here, so a reference is found
 * by the class of the entity it holds ({@link #tryFind}, {@link #allReferenced}).
 */
public class References<T> implements SyntheticEvent {
    private final T entity;

    public References(T entity) {
        this.entity = Objects.requireNonNull(entity, "entity");
    }

    public T entity() { return entity; }

    /** The first entity of the type that the events refer to, or null. JasperFx's {@code TryFindReference<T>}. */
    public static <T> T tryFind(Iterable<? extends EventEnvelope<?>> events, Class<T> entityType) {
        for (var event : events) {
            if (event.data() instanceof References<?> reference && entityType.isInstance(reference.entity())) {
                return entityType.cast(reference.entity());
            }
        }
        return null;
    }

    /** Every entity of the type that the events refer to, in the events' order. JasperFx's {@code AllReferenced<T>}. */
    public static <T> List<T> allReferenced(Iterable<? extends EventEnvelope<?>> events, Class<T> entityType) {
        var entities = new ArrayList<T>();
        for (var event : events) {
            if (event.data() instanceof References<?> reference && entityType.isInstance(reference.entity())) {
                entities.add(entityType.cast(reference.entity()));
            }
        }
        return entities;
    }

    @Override
    public boolean equals(Object other) {
        return other != null && other.getClass() == getClass() && entity.equals(((References<?>) other).entity);
    }

    @Override
    public int hashCode() { return entity.hashCode(); }

    @Override
    public String toString() { return getClass().getSimpleName() + "[" + entity + "]"; }
}
