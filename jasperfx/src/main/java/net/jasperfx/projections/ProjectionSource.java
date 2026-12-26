package net.jasperfx.projections;

import java.util.Collection;

/**
 * A projection as a store registers it: a {@link SubscriptionSource} that says which document types it writes
 * and can run inline. JasperFx's {@code IProjectionSource<TOperations, TQuerySession>}. Building a replay
 * executor is the daemon's.
 */
public interface ProjectionSource extends SubscriptionSource, PublishesTypes {
    /** Whether this projection can be replayed as a member of a composite. True unless overridden. */
    default boolean canParticipateInCompositeReplay() {
        return true;
    }

    /**
     * The projection in the form that runs within the save that appends the events.
     *
     * @throws UnsupportedOperationException when the projection only runs asynchronously
     */
    InlineProjection buildForInline();

    /** The document types this projection writes. */
    @Override
    Collection<Class<?>> publishedTypes();
}
