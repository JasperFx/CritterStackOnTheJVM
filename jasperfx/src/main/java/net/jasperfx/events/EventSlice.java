package net.jasperfx.events;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import net.jasperfx.events.daemon.ActionType;
import net.jasperfx.events.grouping.EventLists;
import net.jasperfx.events.grouping.FanOutRule;
import net.jasperfx.projections.ProjectionBatch;

/**
 * The events that apply to one projected document, with the document's identity and tenant: what a slicer makes
 * of a page of events and what a projection folds. JasperFx's {@code EventSlice<TDoc, TId>}.
 *
 * <p>Not here: {@code BuildOperations} and the publishing through a projection batch, which write, and the
 * fast-forward over a compaction marker, which arrives with stream compaction.
 *
 * @param <S>  the projected document
 * @param <ID> the document's identity
 */
public class EventSlice<S, ID> implements AggregateEventSlice<S> {
    private final List<EventEnvelope<?>> events = new ArrayList<>();
    private final ID id;
    private final String tenantId;
    private StreamActionType actionType;
    private S snapshot;
    private List<Event<?>> raisedEvents;
    private List<Object> publishedMessages;
    private List<Map.Entry<Object, MessageMetadata>> publishedMessagesWithMetadata;
    private ActionType resultingAction = ActionType.NOTHING;

    public EventSlice(ID id, String tenantId) {
        this.id = id;
        this.tenantId = tenantId;
    }

    public EventSlice(ID id, String tenantId, Iterable<? extends EventEnvelope<?>> events) {
        this(id, tenantId);
        if (events != null) events.forEach(this.events::add);
    }

    /** The projected document's identity. */
    public ID id() { return id; }

    @Override
    public String tenantId() { return tenantId; }

    /**
     * Whether the slice starts its stream or appends to it: what was set, else a start when the first event is
     * the stream's first.
     */
    public StreamActionType actionType() {
        if (actionType != null) return actionType;
        return events.get(0).version() == 1 ? StreamActionType.START : StreamActionType.APPEND;
    }

    public EventSlice<S, ID> actionType(StreamActionType actionType) {
        this.actionType = actionType;
        return this;
    }

    @Override
    public S snapshot() { return snapshot; }

    public EventSlice<S, ID> snapshot(S snapshot) {
        this.snapshot = snapshot;
        return this;
    }

    @Override
    public List<EventEnvelope<?>> events() { return Collections.unmodifiableList(events); }

    public int count() { return events.size(); }

    public void addEvent(EventEnvelope<?> event) {
        events.add(event);
    }

    public void addEvents(Iterable<? extends EventEnvelope<?>> events) {
        events.forEach(this.events::add);
    }

    /** The data of every event, in order. */
    public List<Object> allData() {
        var data = new ArrayList<>(events.size());
        for (var event : events) data.add(event.data());
        return data;
    }

    // ---- side effects

    @Override
    public void appendEvent(UUID streamId, Object event) {
        raised().add(Event.of(event).streamId(streamId));
    }

    @Override
    public void appendEvent(String streamKey, Object event) {
        raised().add(Event.of(event).streamKey(streamKey));
    }

    /**
     * Appends to the stream this slice's identity names: a {@code UUID} is the stream's id, a {@code String} its
     * key, and a strong-typed identifier the one it wraps. Any other identity names no stream, and the event is
     * raised with none, as in JasperFx.
     */
    @Override
    public void appendEvent(Object event) {
        var raised = Event.of(event);
        var simple = StrongTypedIds.tryUnwrap(id);
        if (simple instanceof UUID streamId) {
            raised.streamId(streamId);
        } else if (simple instanceof String streamKey) {
            raised.streamKey(streamKey);
        }
        raised().add(raised);
    }

    private List<Event<?>> raised() {
        if (raisedEvents == null) raisedEvents = new ArrayList<>();
        return raisedEvents;
    }

    @Override
    public void publishMessage(Object message) {
        if (publishedMessages == null) publishedMessages = new ArrayList<>();
        publishedMessages.add(message);
    }

    @Override
    public void publishMessage(Object message, MessageMetadata metadata) {
        if (publishedMessagesWithMetadata == null) publishedMessagesWithMetadata = new ArrayList<>();
        publishedMessagesWithMetadata.add(Map.entry(message, metadata));
    }

    @Override
    public List<Event<?>> raisedEvents() {
        return raisedEvents == null ? List.of() : Collections.unmodifiableList(raisedEvents);
    }

    @Override
    public List<Object> publishedMessages() {
        return publishedMessages == null ? List.of() : Collections.unmodifiableList(publishedMessages);
    }

    @Override
    public List<Map.Entry<Object, MessageMetadata>> publishedMessagesWithMetadata() {
        return publishedMessagesWithMetadata == null ? List.of() : Collections.unmodifiableList(publishedMessagesWithMetadata);
    }

    /** Whether a side effect raised an event. */
    public boolean hasRaisedEvents() { return raisedEvents != null; }

    /** Whether a side effect published a message without metadata. */
    public boolean hasPublishedMessages() { return publishedMessages != null; }

    /** Whether a side effect published a message with metadata. */
    public boolean hasPublishedMessagesWithMetadata() { return publishedMessagesWithMetadata != null; }

    /**
     * Hands the published messages to a batch, which sends them when it commits: with the correlation id the
     * slice's events agree on when there is one, else with the tenant alone.
     */
    public void publishMessages(ProjectionBatch batch) {
        var correlationId = agreedCorrelationId();
        for (var message : publishedMessages()) {
            if (correlationId != null) {
                batch.publishMessage(message, new MessageMetadata(tenantId).correlationId(correlationId));
            } else {
                batch.publishMessage(message, tenantId);
            }
        }
    }

    /**
     * Publishes the messages that came without metadata to a sink. Each goes with the correlation id every
     * appended event of the slice agrees on, and with the tenant alone when they do not agree: the slice cannot
     * say which event a message came from, so it vouches only for what all of them share.
     */
    public void publishMessages(MessageSink sink) {
        var correlationId = agreedCorrelationId();
        for (var message : publishedMessages()) {
            if (correlationId != null) {
                sink.publish(message, new MessageMetadata(tenantId).correlationId(correlationId));
            } else {
                sink.publish(message, tenantId);
            }
        }
    }

    private String agreedCorrelationId() {
        String agreed = null;
        for (var event : events) {
            // a synthetic event was never appended, so it says nothing about the flow the slice belongs to
            if (event.data() instanceof SyntheticEvent) continue;

            var correlationId = event.correlationId();
            if (correlationId == null || (agreed != null && !correlationId.equals(agreed))) return null;
            agreed = correlationId;
        }
        return agreed;
    }

    // ---- fan-out and enrichment

    /** Puts the children an event's data holds into the slice as events of their own, behind their parent. */
    public <SRC, CHILD> void fanOut(Class<SRC> sourceType, Function<? super SRC, ? extends Iterable<? extends CHILD>> fanOut) {
        reorderEvents();
        EventLists.fanOut(events, sourceType, fanOut);
    }

    public void applyFanOutRules(Iterable<? extends FanOutRule> rules) {
        // the events are put in order first: a child goes behind its parent
        reorderEvents();
        for (var rule : rules) {
            var result = rule.apply(events);
            if (result != events) {
                var copy = new ArrayList<EventEnvelope<?>>(result);
                events.clear();
                events.addAll(copy);
            }
        }
    }

    private void reorderEvents() {
        // Under a Quick append an inline pass runs before the store assigns sequences, so every sequence is 0 and
        // the position the event had in the pass breaks the tie; an event without one (synthetic, added by a
        // custom grouping) sorts first, as it does in the daemon. Once sequences are known the tiebreak is a
        // constant, and the stable sort keeps the insertion order between equal sequences.
        //
        // An event that two rules put in the slice is kept once. It is told by being the same object, not by
        // Event.equals: a fanned-out child has its parent's id, so by id the children of one parent are one event.
        var seen = Collections.newSetFromMap(new IdentityHashMap<EventEnvelope<?>, Boolean>());
        var distinct = new ArrayList<EventEnvelope<?>>(events.size());
        for (var event : events) {
            if (seen.add(event)) distinct.add(event);
        }
        distinct.sort((x, y) -> {
            var bySequence = Long.compare(x.sequence(), y.sequence());
            return bySequence != 0 ? bySequence : Long.compare(inlineOrder(x), inlineOrder(y));
        });
        events.clear();
        events.addAll(distinct);
    }

    private static long inlineOrder(EventEnvelope<?> event) {
        if (event.sequence() != 0) return 0;
        return event instanceof Event<?> e && e.inlineOrdinal() != null ? e.inlineOrdinal() : -1;
    }

    /**
     * Numbers the events of one inline pass in the order they were appended, for slices to order events that
     * have no sequence yet.
     */
    public static void markInlineOrder(List<? extends EventEnvelope<?>> events) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i) instanceof Event<?> event) event.inlineOrdinal(i);
        }
    }

    /**
     * Replaces an event with a copy carrying other data, for an enrichment that swaps a lean event for a richer
     * one. The copy keeps the event's identity and metadata.
     *
     * @throws IllegalArgumentException when the event is not in the slice
     */
    public <T> Event<T> replaceEvent(EventEnvelope<?> event, T data) {
        var index = -1;
        for (int i = 0; i < events.size() && index < 0; i++) {
            if (events.get(i) == event) index = i;
        }
        // not the object itself: the event of the same id, as JasperFx finds it
        if (index < 0) index = events.indexOf(event);
        if (index < 0) throw new IllegalArgumentException("Cannot find this event within the slice");
        return replaceEvent(index, data);
    }

    public <T> Event<T> replaceEvent(int index, T data) {
        if (index < 0) throw new IndexOutOfBoundsException(index);
        var copy = copyWithData(events.get(index), data);
        events.set(index, copy);
        return copy;
    }

    static <T> Event<T> copyWithData(EventEnvelope<?> event, T data) {
        if (event instanceof Event<?> mutable) return mutable.withData(data);
        return Event.of(data).id(event.id()).sequence(event.sequence()).tenantId(event.tenantId()).version(event.version())
            .streamId(event.streamId()).streamKey(event.streamKey()).timestamp(event.timestamp()).headers(event.headers())
            .correlationId(event.correlationId()).causationId(event.causationId());
    }

    /** Adds an entity the slice's events refer to, as a {@link References} event at the end. */
    public <T> void reference(T entity) {
        events.add(Event.of(new References<>(Objects.requireNonNull(entity, "entity"))));
    }

    /** What applying the slice did to the projected document. {@link ActionType#NOTHING} until recorded. */
    public ActionType resultingAction() { return resultingAction; }

    public void recordAction(ActionType action) {
        this.resultingAction = action;
    }
}
