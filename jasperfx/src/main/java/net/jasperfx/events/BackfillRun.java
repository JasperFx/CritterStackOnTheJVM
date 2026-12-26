package net.jasperfx.events;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import net.jasperfx.projections.ShardName;

/**
 * What a backfill is to cover: the projection, the backfill's name, and for every tenant where to resume and
 * where to stop. JasperFx's {@code BackfillRun}. It is the request; the store's backfill does the reading.
 *
 * <p>A backfill covers the events below the mark where a new version of a projection started
 * ({@link net.jasperfx.projections.AsyncOptions#subscribeFromPriorVersionMark}), so both read the same stored
 * mark, whichever of them starts first.
 */
public final class BackfillRun {
    private final EventDatabase database;
    private final String projectionName;
    private final String backfillName;
    private final List<EventRangeCursor> cursors;
    private int batchSize = 500;
    private Consumer<BackfillProgress> onPage;

    public BackfillRun(EventDatabase database, String projectionName, String backfillName, List<EventRangeCursor> cursors) {
        this.database = Objects.requireNonNull(database, "database");
        this.projectionName = requireText(projectionName, "projectionName");
        this.backfillName = requireText(backfillName, "backfillName");
        this.cursors = List.copyOf(Objects.requireNonNull(cursors, "cursors"));
    }

    public EventDatabase database() { return database; }

    public String projectionName() { return projectionName; }

    public String backfillName() { return backfillName; }

    /** One cursor for every tenant covered; one with a null tenant for a store that keeps one sequence. */
    public List<EventRangeCursor> cursors() { return cursors; }

    /** How many events one page reads. 500 by default. */
    public int batchSize() { return batchSize; }

    public BackfillRun batchSize(int batchSize) { this.batchSize = batchSize; return this; }

    /** Called after every page, or null. */
    public Consumer<BackfillProgress> onPage() { return onPage; }

    public BackfillRun onPage(Consumer<BackfillProgress> onPage) { this.onPage = onPage; return this; }

    /** The key of the stored mark the backfill stops at. */
    public String ceilingKey() { return EventRangeMarks.backfillKey(projectionName, backfillName); }

    /** The key of the stored mark the backfill resumes after. */
    public String cursorKey() { return EventRangeMarks.cursorKey(ceilingKey()); }

    /**
     * The run for a shard read from the store's marks: for every tenant, the stored ceiling (captured now from
     * the progress of the version before the shard's when nothing is stored) and the stored cursor.
     *
     * @param tenants the tenants to cover; null or empty covers the shard's own tenant
     */
    public static BackfillRun fromMarks(EventDatabase database, ShardName liveShard, String backfillName, List<String> tenants) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(liveShard, "liveShard");

        var ceilingKey = EventRangeMarks.backfillKey(liveShard.name(), backfillName);
        var covered = tenants != null && !tenants.isEmpty() ? tenants : java.util.Collections.singletonList(liveShard.tenantId());

        var cursors = new ArrayList<EventRangeCursor>();
        for (var tenantId : covered) {
            var shard = new ShardName(liveShard.name(), liveShard.shardKey(), liveShard.version(), tenantId);
            cursors.add(EventRangeCursor.fromMarks(database, ceilingKey, tenantId,
                () -> EventRangeMarks.findPriorVersionMark(database, shard)));
        }

        return new BackfillRun(database, liveShard.name(), backfillName, cursors);
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isEmpty()) throw new IllegalArgumentException(name + " cannot be empty");
        return value;
    }
}
