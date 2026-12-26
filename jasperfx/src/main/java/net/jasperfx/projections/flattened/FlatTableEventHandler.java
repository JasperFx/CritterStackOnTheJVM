package net.jasperfx.projections.flattened;

import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StreamIdentity;

/** What a flat table projection does for one event type: write its values, or delete its row. */
public sealed interface FlatTableEventHandler permits StatementMap, EventDeleter {
    Class<?> eventType();

    /** Whether the row is the event's stream: no member of the event names the primary key. */
    boolean isStreamIdentified();

    /** The statement for one event of this type, in a store whose streams are identified that way. */
    FlatTableStatement statementFor(EventEnvelope<?> event, StreamIdentity streamIdentity);

    /** The primary key of the event's row: the event's member, or its stream's id or key. */
    static Object primaryKeyOf(
        EventEnvelope<?> event, StreamIdentity streamIdentity, java.util.function.Function<Object, Object> primaryKey) {
        if (primaryKey != null) return primaryKey.apply(event.data());
        return streamIdentity == StreamIdentity.AS_GUID ? event.streamId() : event.streamKey();
    }
}
