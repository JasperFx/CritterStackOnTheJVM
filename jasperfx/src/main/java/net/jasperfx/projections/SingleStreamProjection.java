package net.jasperfx.projections;

import net.jasperfx.events.EventEnvelope;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * A single-stream projection written by hand: the Java path, which needs no annotation processor and no Kotlin.
 * Override {@link #evolve} (or {@link #evolveAsync}). A {@code null} snapshot means "no document yet"; returning
 * {@code null} deletes the document.
 *
 * <p>The events it handles are, in order: the permitted subclasses of a sealed {@code E}, else {@link Handles},
 * else every event (the store cannot filter). See {@link HandledEvents}.</p>
 *
 * <p>It is handed every event of the stream that is an {@code E}, and no other: an event of another type leaves the
 * snapshot as it was. With {@code Object}, or an {@code E} that the direct subclass of this class leaves as a type
 * variable, it is handed every event. {@link Handles} takes nothing out of a stream.</p>
 *
 * @param <S>  the document / aggregate type
 * @param <ID> the stream identity type
 * @param <E>  the events' common base type; {@code Object} when there is none
 */
public abstract class SingleStreamProjection<S, ID, E> {

    /** Apply one event. The default delegates to nothing: override this or {@link #evolveAsync}. */
    public S evolve(S snapshot, ID id, EventEnvelope<? extends E> event) {
        throw new UnsupportedOperationException(getClass().getName() + " overrides neither evolve nor evolveAsync");
    }

    /** The async form; by default the synchronous {@link #evolve}, already completed. */
    public CompletionStage<S> evolveAsync(S snapshot, ID id, ProjectionSession session, EventEnvelope<? extends E> event) {
        return CompletableFuture.completedFuture(evolve(snapshot, id, event));
    }
}
