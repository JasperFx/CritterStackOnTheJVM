package net.jasperfx.projections;

import net.jasperfx.events.EventEnvelope;

import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Applies events to state through handlers that are asynchronous or read through a {@link ProjectionSession}: what
 * the KSP processor generates when a conventional method (or a type's own {@code evolveAsync}) is a Kotlin
 * {@code suspend} function, returns a {@code CompletionStage}, or takes a session. JasperFx's
 * {@code IGeneratedAsyncEvolver}, in the form a store written in any JVM language can run: the stage is completed
 * when the event has been applied.
 *
 * <p>A store runs it to its end before it applies the next event. A projection written by hand has the same form in
 * {@link SingleStreamProjection#evolveAsync}.</p>
 *
 * @param <S> the document / aggregate type
 */
public interface AsyncEvolver<S> {
    /** {@code null} snapshot: no document yet. Completes with {@code null} to delete it. */
    CompletionStage<S> evolveAsync(S snapshot, Object id, ProjectionSession session, EventEnvelope<?> event);

    /** The event types this evolver handles; empty means "every event" (the store cannot filter). */
    Set<Class<?>> handledEventTypes();
}
