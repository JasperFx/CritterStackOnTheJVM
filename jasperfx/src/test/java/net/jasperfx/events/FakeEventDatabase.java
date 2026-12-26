package net.jasperfx.events;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.ShardState;

/**
 * An {@link EventDatabase} held in memory, for the tests of the model that reads one. It stands where the C#
 * tests use a substitute: every answer is a field a test sets, and the calls a test asks about are counted.
 */
public class FakeEventDatabase implements EventDatabase {
    public String identifier = "db1";
    public long progress;
    public final List<ShardState> allProgress = new ArrayList<>();
    public final Map<Instant, Long> floorsAtTime = new HashMap<>();
    public long highestSequence;
    public final Map<String, Long> floors = new HashMap<>();
    public final Map<String, Long> marks = new HashMap<>();
    /** When set, the answer of {@link #trySetProjectionFloor} whatever is asked: another node stored its floor first. */
    public Long floorStoredFirst;
    public boolean supportsFloors = true;
    public boolean supportsMarks = true;
    public final List<String> fetchedFloors = new ArrayList<>();
    public final List<String> floorsSet = new ArrayList<>();

    public static String key(String name, String tenantId) {
        return name + "|" + tenantId;
    }

    public FakeEventDatabase progress(long progress) { this.progress = progress; return this; }

    public FakeEventDatabase progress(ShardState... states) { allProgress.addAll(List.of(states)); return this; }

    public FakeEventDatabase storedFloor(String projectionName, String tenantId, long floor) {
        floors.put(key(projectionName, tenantId), floor);
        return this;
    }

    public FakeEventDatabase mark(String markKey, String tenantId, long mark) {
        marks.put(key(markKey, tenantId), mark);
        return this;
    }

    public FakeEventDatabase withoutFloors() { supportsFloors = false; return this; }

    public FakeEventDatabase withoutMarks() { supportsMarks = false; return this; }

    @Override public String identifier() { return identifier; }

    @Override public URI databaseUri() { return URI.create("fake://" + identifier); }

    @Override
    public long projectionProgressFor(ShardName name) {
        for (var state : allProgress) {
            if (state.shardName().equals(name.identity())) return state.sequence();
        }
        return allProgress.isEmpty() ? progress : 0;
    }

    @Override public Long findEventStoreFloorAtTime(Instant timestamp) { return floorsAtTime.get(timestamp); }

    @Override public long fetchHighestEventSequenceNumber() { return highestSequence; }

    @Override public List<ShardState> allProjectionProgress() { return allProgress; }

    @Override
    public Long fetchProjectionFloor(String projectionName, String tenantId) {
        if (!supportsFloors) throw new UnsupportedOperationException();
        fetchedFloors.add(key(projectionName, tenantId));
        return floors.get(key(projectionName, tenantId));
    }

    @Override
    public long trySetProjectionFloor(String projectionName, String tenantId, long floor) {
        if (!supportsFloors) throw new UnsupportedOperationException();
        floorsSet.add(key(projectionName, tenantId) + "=" + floor);
        if (floorStoredFirst != null) return floorStoredFirst;
        return floors.computeIfAbsent(key(projectionName, tenantId), k -> floor);
    }

    @Override
    public Long fetchEventRangeMark(String key, String tenantId) {
        if (!supportsMarks) throw new UnsupportedOperationException();
        return marks.get(key(key, tenantId));
    }

    @Override
    public long trySetEventRangeMark(String key, String tenantId, long mark) {
        if (!supportsMarks) throw new UnsupportedOperationException();
        return marks.computeIfAbsent(key(key, tenantId), k -> mark);
    }
}
