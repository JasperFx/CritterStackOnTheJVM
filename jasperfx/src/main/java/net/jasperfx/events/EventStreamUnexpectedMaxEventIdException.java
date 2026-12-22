package net.jasperfx.events;

/**
 * The stream's version on the server is not the one the append expected: JasperFx's
 * {@code EventStreamUnexpectedMaxEventIdException}, a concurrency failure.
 */
public class EventStreamUnexpectedMaxEventIdException extends RuntimeException {
    private final Object id;
    private final Class<?> aggregateType;
    private final long expected;
    private final long actual;

    public EventStreamUnexpectedMaxEventIdException(Object id, Class<?> aggregateType, long expected, long actual) {
        super("Unexpected starting version number for event stream '" + id + "', expected " + expected + " but was " + actual);
        this.id = id;
        this.aggregateType = aggregateType;
        this.expected = expected;
        this.actual = actual;
    }

    public Object id() { return id; }
    public Class<?> aggregateType() { return aggregateType; }
    public long expected() { return expected; }
    public long actual() { return actual; }
}
