package net.jasperfx.events;

import net.jasperfx.ConcurrencyException;

/**
 * The stream's version on the server is not the one the append expected: JasperFx's
 * {@code EventStreamUnexpectedMaxEventIdException}, a {@link ConcurrencyException}.
 */
public class EventStreamUnexpectedMaxEventIdException extends ConcurrencyException {
    private final Class<?> aggregateType;
    private final long expected;
    private final long actual;

    public EventStreamUnexpectedMaxEventIdException(Object id, Class<?> aggregateType, long expected, long actual) {
        this(id, aggregateType, expected, actual, null);
    }

    /** With what the database said, kept as the cause. */
    public EventStreamUnexpectedMaxEventIdException(Object id, Class<?> aggregateType, long expected, long actual, Throwable cause) {
        super("Unexpected starting version number for event stream '" + id + "', expected " + expected + " but was " + actual,
            aggregateType, id, cause);
        this.aggregateType = aggregateType;
        this.expected = expected;
        this.actual = actual;
    }

    /** The stream's id or key. */
    public Object id() { return getId(); }

    public Class<?> aggregateType() { return aggregateType; }

    /** The version the append expected; -1 when it named none, as in Marten. */
    public long expected() { return expected; }

    /** The version the stream was at. */
    public long actual() { return actual; }
}
