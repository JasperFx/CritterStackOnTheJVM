package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jasperfx.events.MessageMetadata;
import net.jasperfx.events.MessageSink;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.daemon.ProjectionStorage;

/** EventTests/Projections/FakeOperations.cs: storage operations that hand back the storages they were given. */
public final class FakeOperations implements StorageOperations {
    private final Map<Class<?>, ProjectionStorage<?, ?>> storages = new HashMap<>();
    public boolean enableSideEffectsOnInlineProjections;
    public MessageSink messageSink;
    public boolean wasClosed;
    public boolean fetchStorageWasCalled;
    public final List<String> storageTenants = new ArrayList<>();

    public <S, ID> FakeOperations with(Class<S> documentType, ProjectionStorage<S, ID> storage) {
        storages.put(documentType, storage);
        return this;
    }

    public FakeOperations withSideEffects(MessageSink sink) {
        enableSideEffectsOnInlineProjections = true;
        messageSink = sink;
        return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <S, ID> ProjectionStorage<S, ID> fetchProjectionStorage(Class<S> documentType, String tenantId) {
        fetchStorageWasCalled = true;
        storageTenants.add(tenantId);
        var storage = storages.get(documentType);
        if (storage == null) throw new UnsupportedOperationException("no storage for " + documentType.getName());
        return (ProjectionStorage<S, ID>) storage;
    }

    @Override public boolean enableSideEffectsOnInlineProjections() { return enableSideEffectsOnInlineProjections; }

    @Override
    public MessageSink messageSink() {
        if (messageSink == null) throw new UnsupportedOperationException("no message sink");
        return messageSink;
    }

    @Override
    public <T> T load(Class<T> type, Object id) {
        throw new UnsupportedOperationException();
    }

    @Override public void close() { wasClosed = true; }

    /** A sink that keeps what it was handed, by the form it was handed in. */
    public static final class RecordingSink implements MessageSink {
        public record WithTenant(Object message, String tenantId) {}
        public record WithMetadata(Object message, MessageMetadata metadata) {}

        public final List<WithTenant> publishedWithTenantOnly = new ArrayList<>();
        public final List<WithMetadata> publishedWithMetadata = new ArrayList<>();

        @Override public void publish(Object message, String tenantId) { publishedWithTenantOnly.add(new WithTenant(message, tenantId)); }
        @Override public void publish(Object message, MessageMetadata metadata) { publishedWithMetadata.add(new WithMetadata(message, metadata)); }
    }
}
