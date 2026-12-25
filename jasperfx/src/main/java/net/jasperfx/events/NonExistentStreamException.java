package net.jasperfx.events;

/**
 * An append that needs its stream to be stored found none: JasperFx's {@code NonExistentStreamException}.
 * {@code appendOptimistic} and {@code appendExclusive} read the stream's version at the call and raise it there.
 * Not a {@link net.jasperfx.ConcurrencyException}, as in JasperFx: trying again would fail again.
 */
public class NonExistentStreamException extends RuntimeException {
    private final Object id;

    public NonExistentStreamException(Object id) {
        this("Attempt to append to a nonexistent event stream '" + id + "'. appendOptimistic and appendExclusive require the "
            + "stream to already exist in this session's tenant; call startStream first, or use plain append, which starts "
            + "the stream when it is missing.", id);
    }

    /** For a refusal with its own wording about the same missing stream. */
    protected NonExistentStreamException(String message, Object id) {
        super(message);
        this.id = id;
    }

    /** The stream's id or key. */
    public Object id() { return id; }
}
