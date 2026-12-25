package net.jasperfx.events;

/**
 * A stream was started under an id that is already stored: JasperFx's {@code ExistingStreamIdCollisionException}.
 * Not a {@link net.jasperfx.ConcurrencyException}, as in JasperFx: starting it again would fail again.
 */
public class ExistingStreamIdCollisionException extends RuntimeException {
    private final Object id;
    private final Class<?> aggregateType;

    public ExistingStreamIdCollisionException(Object id) {
        this(id, null, null);
    }

    public ExistingStreamIdCollisionException(Object id, Class<?> aggregateType) {
        this(id, aggregateType, null);
    }

    /** With what the database said, kept as the cause. */
    public ExistingStreamIdCollisionException(Object id, Class<?> aggregateType, Throwable cause) {
        super("Stream with id '" + id + "' already exists. startStream requires a new id; to add events to an existing stream use "
            + "append (which starts the stream if it is missing) or fetchForWriting, and make create commands idempotent on the stream id.",
            cause);
        this.id = id;
        this.aggregateType = aggregateType;
    }

    /** The stream's id or key. */
    public Object id() { return id; }

    /** The aggregate type the stream was being started for, or null. */
    public Class<?> aggregateType() { return aggregateType; }
}
