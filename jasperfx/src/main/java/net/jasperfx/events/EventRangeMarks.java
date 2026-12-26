package net.jasperfx.events;

import net.jasperfx.projections.ShardName;

/**
 * The keys of the event-range marks a store keeps, and the capture of a prior version's mark. JasperFx's
 * {@code EventRangeMarks}. The keys are stored, so their text is JasperFx's.
 */
public final class EventRangeMarks {
    private EventRangeMarks() {
    }

    /** The key of a stored-event rewrite's ceiling: {@code rewrite:{name}}. */
    public static String rewriteKey(String rewriteName) {
        requireText(rewriteName, "rewriteName");
        return "rewrite:" + rewriteName;
    }

    /** The key of a projection backfill's ceiling: {@code backfill:{projection}:{backfill}}. */
    public static String backfillKey(String projectionName, String backfillName) {
        requireText(projectionName, "projectionName");
        requireText(backfillName, "backfillName");
        return "backfill:" + projectionName + ":" + backfillName;
    }

    /** The key of the cursor that goes with a ceiling: {@code {key}:cursor}. */
    public static String cursorKey(String markKey) {
        requireText(markKey, "markKey");
        return markKey + ":cursor";
    }

    /**
     * Where the version before this shard's stopped: the progress of the highest earlier version of the same
     * projection, key and tenant, or the shard's own progress when there is no earlier version.
     */
    public static long findPriorVersionMark(EventDatabase database, ShardName liveShard) {
        requireNonNull(database, "database");
        requireNonNull(liveShard, "liveShard");

        var prior = findPriorVersionProgress(database, liveShard);
        return prior != null ? prior : database.projectionProgressFor(liveShard);
    }

    /**
     * The ceiling of a backfill for this shard: the stored mark when there is one, else the prior version's mark,
     * stored on the way so that every node and job uses the one value.
     */
    public static long captureBackfillCeiling(EventDatabase database, ShardName liveShard, String backfillName) {
        requireNonNull(database, "database");
        requireNonNull(liveShard, "liveShard");

        var key = backfillKey(liveShard.name(), backfillName);
        var stored = database.fetchEventRangeMark(key, liveShard.tenantId());
        if (stored != null) return stored;

        var mark = findPriorVersionMark(database, liveShard);
        return database.trySetEventRangeMark(key, liveShard.tenantId(), mark);
    }

    static Long findPriorVersionProgress(EventDatabase database, ShardName name) {
        if (name.version() <= 1) return null;

        Long mark = null;
        int priorVersion = 0;
        for (var state : database.allProjectionProgress()) {
            var parsed = ShardName.tryParse(state.shardName());
            if (parsed == null) continue;
            if (parsed.version() >= name.version() || parsed.version() < priorVersion) continue;
            if (!parsed.name().equalsIgnoreCase(name.name())) continue;
            if (!parsed.shardKey().equalsIgnoreCase(name.shardKey())) continue;
            if (!java.util.Objects.equals(parsed.tenantId(), name.tenantId())) continue;

            priorVersion = parsed.version();
            mark = state.sequence();
        }

        return mark;
    }

    private static void requireText(String value, String name) {
        if (value == null) throw new NullPointerException(name);
        if (value.isEmpty()) throw new IllegalArgumentException(name + " cannot be empty");
    }

    private static void requireNonNull(Object value, String name) {
        if (value == null) throw new NullPointerException(name);
    }
}
