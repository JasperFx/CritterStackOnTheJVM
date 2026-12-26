package net.jasperfx.projections.flattened;

import java.util.Objects;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StreamIdentity;

/** An event type that deletes its row. Marten's {@code EventDeleter}. */
public final class EventDeleter<T> implements FlatTableEventHandler {
    private final FlatTable table;
    private final Class<T> eventType;
    private final Function<Object, Object> primaryKey;

    EventDeleter(FlatTable table, Class<T> eventType, Function<Object, Object> primaryKey) {
        this.table = Objects.requireNonNull(table, "table");
        this.eventType = Objects.requireNonNull(eventType, "eventType");
        this.primaryKey = primaryKey;
    }

    @Override
    public Class<T> eventType() { return eventType; }

    @Override
    public boolean isStreamIdentified() { return primaryKey == null; }

    @Override
    public FlatTableStatement statementFor(EventEnvelope<?> event, StreamIdentity streamIdentity) {
        return new FlatTableStatement.Delete(
            table.primaryKeyColumns().get(0), FlatTableEventHandler.primaryKeyOf(event, streamIdentity, primaryKey));
    }
}
