package net.jasperfx.projections.flattened;

import java.util.ArrayList;
import java.util.List;
import net.jasperfx.events.MessageSink;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.daemon.ProjectionStorage;

/** A store's session that keeps the flat table statements it was handed. */
public final class FlatTableSession implements StorageOperations, FlatTableOperations {
    public record Queued(String table, FlatTableStatement statement) {
    }

    public final List<Queued> queued = new ArrayList<>();

    @Override
    public void queueFlatTableStatement(FlatTable table, Class<?> eventType, FlatTableStatement statement) {
        queued.add(new Queued(table.qualifiedName(), statement));
    }

    public List<FlatTableStatement> statements() {
        return queued.stream().map(Queued::statement).toList();
    }

    @Override
    public <S, ID> ProjectionStorage<S, ID> fetchProjectionStorage(Class<S> documentType, String tenantId) {
        throw new UnsupportedOperationException();
    }

    @Override public boolean enableSideEffectsOnInlineProjections() { return false; }
    @Override public MessageSink messageSink() { throw new UnsupportedOperationException(); }
    @Override public <T> T load(Class<T> type, Object id) { throw new UnsupportedOperationException(); }
    @Override public void close() { }
}
