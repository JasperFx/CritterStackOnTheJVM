package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.events.daemon.AggregationScope;
import net.jasperfx.events.daemon.ProjectionStorage;

/**
 * A projection storage held in memory, which says what was asked of it. It stands in for the substitutes and the
 * hand-written storages of JasperFx's EventTests.
 */
public final class FakeStorage<S, ID> implements ProjectionStorage<S, ID> {
    public final Map<ID, S> documents = new LinkedHashMap<>();
    /** The identities of the last {@code loadMany}, as they were asked for. */
    public List<ID> loadedIds = List.of();
    public final List<String> calls = new ArrayList<>();

    private final Function<S, ID> identity;
    private final BiConsumer<S, ID> setIdentity;

    public FakeStorage(Function<S, ID> identity, BiConsumer<S, ID> setIdentity) {
        this.identity = identity;
        this.setIdentity = setIdentity;
    }

    /** A storage of documents that hold no identity. */
    public FakeStorage() {
        this(document -> null, (document, id) -> { });
    }

    @Override public String tenantId() { return StorageConstants.DEFAULT_TENANT_ID; }
    @Override public void setIdentity(S document, ID id) { setIdentity.accept(document, id); }
    @Override public ID identity(S document) { return identity.apply(document); }

    @Override public void hardDelete(S snapshot) { calls.add("hardDelete"); }
    @Override public void unDelete(S snapshot) { calls.add("unDelete"); }
    @Override public void store(S snapshot) { calls.add("store"); }
    @Override public void delete(ID id) { calls.add("delete " + id); documents.remove(id); }
    @Override public void hardDelete(S snapshot, String tenantId) { calls.add("hardDelete in " + tenantId); }
    @Override public void unDelete(S snapshot, String tenantId) { calls.add("unDelete in " + tenantId); }

    @Override
    public void store(S snapshot, ID id, String tenantId) {
        calls.add("store " + id + " in " + tenantId);
        documents.put(id, snapshot);
    }

    @Override
    public void delete(ID id, String tenantId) {
        calls.add("delete " + id + " in " + tenantId);
        documents.remove(id);
    }

    @Override
    public void hardDeleteById(ID id) {
        calls.add("hardDeleteById " + id);
        documents.remove(id);
    }

    @Override
    public Map<ID, S> loadMany(Collection<ID> identities) {
        loadedIds = List.copyOf(identities);
        var found = new LinkedHashMap<ID, S>();
        for (var id : identities) {
            if (documents.containsKey(id)) found.put(id, documents.get(id));
        }
        return found;
    }

    @Override
    public void storeProjection(S aggregate, EventEnvelope<?> lastEvent, AggregationScope scope) {
        calls.add("storeProjection");
    }

    @Override public void archiveStream(ID sliceId, String tenantId) { calls.add("archiveStream " + sliceId); }
    @Override public S load(ID id) { return documents.get(id); }
}
