package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.jasperfx.events.EventRegistry;

/** The {@code FakeGraph} of JasperFx's EventTests: a projection graph with nothing of a store's behind it. */
public final class FakeGraph extends ProjectionGraph {
    public final List<Object> added = new ArrayList<>();
    public final Set<Class<?>> unregisteredTagTypes = new HashSet<>();
    public final EventRegistry events;

    public FakeGraph() {
        this(new EventRegistry());
    }

    public FakeGraph(EventRegistry events) {
        super(events, "tests");
        this.events = events;
    }

    public void addAfterTheStoreWasBuilt(ProjectionSource source) {
        appendProjectionSource(source);
    }

    public void subscribe(SubscriptionSource subscription) {
        registerSubscription(subscription);
    }

    @Override
    protected void onAddProjection(Object projection) {
        added.add(projection);
    }

    @Override
    protected boolean isRegisteredTagType(Class<?> tagType) {
        return !unregisteredTagTypes.contains(tagType);
    }
}
