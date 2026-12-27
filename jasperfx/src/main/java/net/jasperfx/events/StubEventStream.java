package net.jasperfx.events;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * An {@link EventStream} with no store behind it, for the unit tests of a handler that takes one: JasperFx's
 * {@code StubEventStream<T>}. It hands out the aggregate it was given and records what the handler appends.
 *
 * <pre>{@code
 * var stream = new StubEventStream<>(new Booking(10));
 * BookingHandler.handle(new ReserveSeats(2), stream);
 * assertEquals(List.of(new SeatsReserved(2)), stream.eventsAppended());
 * }</pre>
 *
 * @param <T> the aggregate type
 */
public class StubEventStream<T> implements EventStream<T> {
    private final T aggregate;
    private final EventRegistry registry;
    private final List<Object> appended = new ArrayList<>();
    private UUID id = UUID.randomUUID();
    private String key = UUID.randomUUID().toString();
    private long startingVersion;
    private long currentVersion;
    private boolean alwaysEnforceConsistency;

    /** Over {@code aggregate}, or over null for a stream that does not exist yet; events are named by the conventions, and tagged with whatever they name. */
    public StubEventStream(T aggregate) {
        this(aggregate, new EventRegistry(false));
    }

    /** With the event type names of {@code registry}. */
    public StubEventStream(T aggregate, EventRegistry registry) {
        this.aggregate = aggregate;
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /** What the handler appended, as it appended it, in order. */
    public List<Object> eventsAppended() { return appended; }

    @Override public T aggregate() { return aggregate; }

    /** 0 until set: the stub guesses no version. */
    @Override public long startingVersion() { return startingVersion; }
    public StubEventStream<T> startingVersion(long version) { this.startingVersion = version; return this; }

    /** 0 until set, whatever was appended. */
    @Override public long currentVersion() { return currentVersion; }
    public StubEventStream<T> currentVersion(long version) { this.currentVersion = version; return this; }

    /** A new id for each stub until set. */
    @Override public UUID id() { return id; }
    public StubEventStream<T> id(UUID id) { this.id = id; return this; }

    /** A new key for each stub until set. */
    @Override public String key() { return key; }
    public StubEventStream<T> key(String key) { this.key = key; return this; }

    /** {@link #eventsAppended()}, each in an envelope with its type's name. */
    @Override
    public List<Event<?>> events() {
        List<Event<?>> events = new ArrayList<>(appended.size());
        for (Object event : appended) events.add(registry.buildEvent(event));
        return events;
    }

    @Override public void appendOne(Object event) { appended.add(Objects.requireNonNull(event, "event")); }

    @Override public void appendMany(Object... events) { for (Object event : events) appendOne(event); }

    @Override public void appendMany(Iterable<?> events) { for (Object event : events) appendOne(event); }

    @Override public boolean alwaysEnforceConsistency() { return alwaysEnforceConsistency; }
    @Override public void alwaysEnforceConsistency(boolean value) { this.alwaysEnforceConsistency = value; }

    /** Does nothing: there is no save to move on from. */
    @Override public void tryFastForwardVersion() {}
}
