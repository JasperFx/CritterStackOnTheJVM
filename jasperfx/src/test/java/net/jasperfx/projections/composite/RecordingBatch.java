package net.jasperfx.projections.composite;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.jasperfx.events.Event;
import net.jasperfx.events.StreamAction;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.FakeOperations;
import net.jasperfx.projections.ProjectionBatch;

/** A batch that keeps the sessions it handed out and the progress it was told, for the composite tests. */
public final class RecordingBatch implements ProjectionBatch {
    public final Map<String, FakeOperations> sessions = new LinkedHashMap<>();
    public final List<EventRange> progress = new ArrayList<>();
    public boolean wasClosed;

    @Override
    public FakeOperations sessionForTenant(String tenantId) {
        var session = new FakeOperations();
        sessions.put(tenantId, session);
        return session;
    }

    @Override public void execute() { }
    @Override public void quickAppendEventWithVersion(StreamAction action, Event<?> event) { }
    @Override public void updateStreamVersion(StreamAction action) { }
    @Override public void quickAppendEvents(StreamAction action) { }
    @Override public void publishMessage(Object message, String tenantId) { }
    @Override public void recordProgress(EventRange range) { progress.add(range); }
    @Override public void close() { wasClosed = true; }
}
