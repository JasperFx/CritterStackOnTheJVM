package net.jasperfx.projections;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import net.jasperfx.events.EventDatabase;
import net.jasperfx.events.EventRangeMarks;
import net.jasperfx.events.daemon.ShardExecutionMode;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteDocuments;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteTableData;

/**
 * How a projection or subscription runs in the asynchronous daemon: its batch size, what a rebuild tears down,
 * and where it starts reading. JasperFx's {@code AsyncOptions}, with its defaults.
 *
 * <p>The starting position is decided against an {@link EventDatabase}, the store's contract: this class holds
 * the rule and reads the database through it, and does no work of its own.
 */
public class AsyncOptions {
    private final List<ProjectionCleanupAction> cleanups = new ArrayList<>();
    private final List<Class<?>> storageTypes = new ArrayList<>();
    private final List<PositionStrategy> strategies = new ArrayList<>();
    private Integer maximumHopperSize;
    private int batchSize = 500;
    private boolean enableDocumentTrackingByIdentity;
    private boolean teardownDataOnRebuild = true;
    private boolean deletePublishedTypesOnTeardown = true;
    private boolean gateSideEffectsBehindPriorVersion = true;
    private int cacheLimitPerTenant;
    private int rebuildFlushThreshold;
    private SliceIndexOptions sliceIndex;

    /** What a rebuild removes first, in the order it was asked for. */
    public List<ProjectionCleanupAction> cleanUps() { return Collections.unmodifiableList(cleanups); }

    /** The most events one page holds. 500 by default. */
    public int batchSize() { return batchSize; }

    public AsyncOptions batchSize(int batchSize) { this.batchSize = batchSize; return this; }

    /** The most events loaded and waiting for the shard. Two pages unless set. */
    public int maximumHopperSize() { return maximumHopperSize != null ? maximumHopperSize : 2 * batchSize; }

    public AsyncOptions maximumHopperSize(int maximumHopperSize) { this.maximumHopperSize = maximumHopperSize; return this; }

    /** The document types the shard writes, whose storage has to exist before it starts. */
    public List<Class<?>> storageTypes() { return storageTypes; }

    /** Whether the shard's sessions keep an identity map. False by default. */
    public boolean enableDocumentTrackingByIdentity() { return enableDocumentTrackingByIdentity; }

    public AsyncOptions enableDocumentTrackingByIdentity(boolean value) { this.enableDocumentTrackingByIdentity = value; return this; }

    /** Whether a rebuild removes the projection's data first. True by default. */
    public boolean teardownDataOnRebuild() { return teardownDataOnRebuild; }

    public AsyncOptions teardownDataOnRebuild(boolean value) { this.teardownDataOnRebuild = value; return this; }

    /** Whether a teardown removes the types the projection publishes. True by default; a composite turns it off for a member it keeps. */
    public boolean deletePublishedTypesOnTeardown() { return deletePublishedTypesOnTeardown; }

    public AsyncOptions deletePublishedTypesOnTeardown(boolean value) { this.deletePublishedTypesOnTeardown = value; return this; }

    /**
     * Whether a new version of the projection holds its side effects back until it has passed the mark of the
     * version before it. True by default.
     */
    public boolean gateSideEffectsBehindPriorVersion() { return gateSideEffectsBehindPriorVersion; }

    public AsyncOptions gateSideEffectsBehindPriorVersion(boolean value) { this.gateSideEffectsBehindPriorVersion = value; return this; }

    /** How many aggregates the shard keeps cached per tenant. 0, the default, keeps none. */
    public int cacheLimitPerTenant() { return cacheLimitPerTenant; }

    public AsyncOptions cacheLimitPerTenant(int value) { this.cacheLimitPerTenant = value; return this; }

    /** How many aggregates a rebuild holds before it writes them. 0, the default, writes every batch. */
    public int rebuildFlushThreshold() { return rebuildFlushThreshold; }

    public AsyncOptions rebuildFlushThreshold(int value) { this.rebuildFlushThreshold = value; return this; }

    /** The slice index's settings, or null when the projection keeps no slice index. */
    public SliceIndexOptions sliceIndex() { return sliceIndex; }

    /** Turns the slice index on and returns its settings; called again, returns the same settings. */
    public SliceIndexOptions useSliceIndex() {
        if (sliceIndex == null) sliceIndex = new SliceIndexOptions();
        return sliceIndex;
    }

    public SliceIndexOptions useSliceIndex(SliceIndexRetention retention) {
        Objects.requireNonNull(retention, "retention");
        return useSliceIndex().retention(retention);
    }

    /** A rebuild removes every document of the type, and the type's storage is made ready before the shard starts. */
    public void deleteViewTypeOnTeardown(Class<?> type) {
        cleanups.add(new DeleteDocuments(type));
        storageTypes.add(type);
    }

    /** A rebuild removes every row of the table, named as the store names a table. */
    public void deleteDataInTableOnTeardown(String tableIdentifier) {
        cleanups.add(new DeleteTableData(tableIdentifier));
    }

    /** Adds a teardown of every table the projection says it writes, once each. For the code that registers a projection. */
    public void deleteTablesPublishedBy(Object projection) {
        if (!(projection instanceof PublishesTables publisher)) return;

        for (var table : publisher.publishedTableNames()) {
            var cleanUp = new DeleteTableData(table);
            if (!cleanups.contains(cleanUp)) cleanups.add(cleanUp);
        }
    }

    /**
     * Adds a teardown of every type a projection outside the {@link ProjectionBase} family says it publishes.
     * For the code that registers a projection.
     */
    public void deleteTypesPublishedBy(Object projection) {
        if (projection instanceof ProjectionBase || !(projection instanceof PublishesTypes publisher)) return;

        var types = publisher.publishedTypes();
        if (types == null) return;
        for (var type : types) {
            if (type == null || storageTypes.contains(type)) continue;
            deleteViewTypeOnTeardown(type);
        }
    }

    /**
     * Where a shard starts. A stored floor wins over the position configured in code for the database, except
     * for {@link #subscribeFromPresent}, which ignores what is stored.
     */
    public Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database) {
        var strategy = matchStrategy(database);

        var stored = storedFloor(strategy, name, database);
        if (stored != null) {
            long floor = stored;
            // a floor below the backfill's mark would replay events the backfill also covers
            if (strategy instanceof FromPriorVersionMark priorVersionMark && mode == ShardExecutionMode.CONTINUOUS) {
                floor = Math.max(floor, priorVersionMark.capture(name, database));
            }
            return FromSequence.startAt(floor, name, database);
        }

        return strategy.determineStartingPosition(highWaterMark, name, mode, database);
    }

    /** The sequence a rebuild of the shard replays from: the stored floor, else the configured one, else 0. */
    public long determineRebuildFloor(ShardName name, EventDatabase database) {
        var strategy = matchStrategy(database);
        var stored = storedFloor(strategy, name, database);
        return stored != null ? stored : strategy.rebuildFloor(name, database);
    }

    private static Long storedFloor(PositionStrategy strategy, ShardName name, EventDatabase database) {
        // FromPresent ignores stored state by design: it always jumps to the live high water
        if (strategy instanceof FromPresent) return null;

        // FromFirstRun cannot work without the seam, so its refusal surfaces as a failed start
        if (strategy instanceof FromFirstRun) return database.fetchProjectionFloor(name.name(), name.tenantId());

        try {
            return database.fetchProjectionFloor(name.name(), name.tenantId());
        } catch (UnsupportedOperationException e) {
            // a store without the seam has no stored floors: the configured strategy decides alone
            return null;
        }
    }

    /** Whether the shard, in this database, starts from the present and so ignores stored progress. */
    public boolean usesFromPresent(EventDatabase database) { return matchStrategy(database) instanceof FromPresent; }

    private PositionStrategy matchStrategy(EventDatabase database) {
        for (var strategy : strategies) {
            var identifier = strategy.databaseIdentifier();
            if (identifier != null && !identifier.isEmpty() && identifier.equalsIgnoreCase(database.identifier())) return strategy;
        }
        for (var strategy : strategies) {
            var identifier = strategy.databaseIdentifier();
            if (identifier == null || identifier.isEmpty()) return strategy;
        }
        return CatchUp.INSTANCE;
    }

    /**
     * The settings changed from their defaults that only a shard of its own can honor, by name. A composite
     * projection reports these for its members, which run inside the composite's shard.
     */
    public List<String> changedShardSettings() {
        var settings = new ArrayList<String>();
        var defaults = new AsyncOptions();

        if (batchSize != defaults.batchSize) settings.add("batchSize");
        if (maximumHopperSize != null) settings.add("maximumHopperSize");
        if (enableDocumentTrackingByIdentity != defaults.enableDocumentTrackingByIdentity) settings.add("enableDocumentTrackingByIdentity");
        if (gateSideEffectsBehindPriorVersion != defaults.gateSideEffectsBehindPriorVersion) settings.add("gateSideEffectsBehindPriorVersion");
        if (!strategies.isEmpty()) settings.add("its starting position (subscribeFrom*/subscribeAsInlineToAsync)");

        return settings;
    }

    /** Starts at the high-water mark of the moment the shard starts, in every database. */
    public AsyncOptions subscribeFromPresent() { return subscribeFromPresent(null); }

    /** Starts at the high-water mark of the moment the shard starts, in the one database. */
    public AsyncOptions subscribeFromPresent(String databaseIdentifier) {
        strategies.add(new FromPresent(databaseIdentifier));
        return this;
    }

    /** Starts at the first event at or after the time, in every database. */
    public AsyncOptions subscribeFromTime(Instant eventTimestampFloor) { return subscribeFromTime(eventTimestampFloor, null); }

    public AsyncOptions subscribeFromTime(Instant eventTimestampFloor, String databaseIdentifier) {
        strategies.add(new FromTime(databaseIdentifier, Objects.requireNonNull(eventTimestampFloor, "eventTimestampFloor")));
        return this;
    }

    /** Starts after the sequence, in every database. */
    public AsyncOptions subscribeFromSequence(long sequenceFloor) { return subscribeFromSequence(sequenceFloor, null); }

    public AsyncOptions subscribeFromSequence(long sequenceFloor, String databaseIdentifier) {
        strategies.add(new FromSequence(databaseIdentifier, sequenceFloor));
        return this;
    }

    /**
     * Starts at the high-water mark of the projection's first run, stored as its floor, so that every later
     * start and every rebuild begin there. Needs a store that keeps projection floors.
     */
    public AsyncOptions subscribeFromFirstRun() { return subscribeFromFirstRun(null); }

    public AsyncOptions subscribeFromFirstRun(String databaseIdentifier) {
        strategies.add(new FromFirstRun(databaseIdentifier));
        return this;
    }

    /**
     * Starts a new version of the projection where the version before it stopped, the events below that being a
     * named backfill's to cover. Needs a store that keeps event-range marks.
     */
    public AsyncOptions subscribeFromPriorVersionMark(String backfillName) { return subscribeFromPriorVersionMark(backfillName, null); }

    public AsyncOptions subscribeFromPriorVersionMark(String backfillName, String databaseIdentifier) {
        Objects.requireNonNull(backfillName, "backfillName");
        if (backfillName.isEmpty()) throw new IllegalArgumentException("backfillName cannot be empty");
        strategies.add(new FromPriorVersionMark(databaseIdentifier, backfillName));
        return this;
    }

    /** True when any starting position of these options is a prior version's mark. */
    public boolean startsFromPriorVersionMark() {
        for (var strategy : strategies) {
            if (strategy instanceof FromPriorVersionMark) return true;
        }
        return false;
    }

    /** The backfill named for every database, or null when the position for every database is another one. */
    public String priorVersionMarkBackfillName() { return priorVersionMarkBackfillName(null); }

    /** The backfill named for the database, or null when its starting position is not a prior version's mark. */
    public String priorVersionMarkBackfillName(String databaseIdentifier) {
        PositionStrategy strategy = null;
        if (databaseIdentifier != null && !databaseIdentifier.isEmpty()) {
            for (var candidate : strategies) {
                var identifier = candidate.databaseIdentifier();
                if (identifier != null && !identifier.isEmpty() && identifier.equalsIgnoreCase(databaseIdentifier)) {
                    strategy = candidate;
                    break;
                }
            }
        }
        if (strategy == null) {
            for (var candidate : strategies) {
                var identifier = candidate.databaseIdentifier();
                if (identifier == null || identifier.isEmpty()) {
                    strategy = candidate;
                    break;
                }
            }
        }
        return strategy instanceof FromPriorVersionMark mark ? mark.backfillName : null;
    }

    /**
     * For a projection moved from inline to asynchronous: with no progress of its own it starts at the highest
     * sequence stored, because the inline projection has covered everything below.
     */
    public AsyncOptions subscribeAsInlineToAsync() {
        strategies.add(new InlineToAsync());
        return this;
    }

    /**
     * Where a shard starts.
     *
     * @param floor                     the sequence the shard reads after
     * @param shouldUpdateProgressFirst whether the shard's progression is to be written at the floor before it reads
     * @param pinnedFloor               the floor this start stored for the projection, or null when it stored none
     */
    public record Position(long floor, boolean shouldUpdateProgressFirst, Long pinnedFloor) {
        public Position(long floor, boolean shouldUpdateProgressFirst) {
            this(floor, shouldUpdateProgressFirst, null);
        }
    }

    private interface PositionStrategy {
        String databaseIdentifier();

        Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database);

        default long rebuildFloor(ShardName name, EventDatabase database) { return 0; }
    }

    private static final class InlineToAsync implements PositionStrategy {
        @Override public String databaseIdentifier() { return null; }

        @Override
        public Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database) {
            long current = database.projectionProgressFor(name);
            if (current > 0) return new Position(current, false);

            return new Position(database.fetchHighestEventSequenceNumber(), true);
        }
    }

    private record FromSequence(String databaseIdentifier, long sequence) implements PositionStrategy {
        @Override
        public Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database) {
            if (mode == ShardExecutionMode.REBUILD) return new Position(sequence, true);
            return startAt(sequence, name, database);
        }

        @Override public long rebuildFloor(ShardName name, EventDatabase database) { return sequence; }

        static Position startAt(long floor, ShardName name, EventDatabase database) {
            long current = database.projectionProgressFor(name);
            return current >= floor ? new Position(current, false) : new Position(floor, true);
        }
    }

    private record FromFirstRun(String databaseIdentifier) implements PositionStrategy {
        @Override
        public Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database) {
            long floor = database.trySetProjectionFloor(name.name(), name.tenantId(), highWaterMark);
            var position = FromSequence.startAt(floor, name, database);
            return new Position(position.floor(), position.shouldUpdateProgressFirst(), floor);
        }
    }

    private static final class FromPriorVersionMark implements PositionStrategy {
        private final String databaseIdentifier;
        private final String backfillName;

        FromPriorVersionMark(String databaseIdentifier, String backfillName) {
            this.databaseIdentifier = databaseIdentifier;
            this.backfillName = backfillName;
        }

        @Override public String databaseIdentifier() { return databaseIdentifier; }

        @Override
        public Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database) {
            // a rebuild replays the whole history, which the projection's own code now covers
            if (mode == ShardExecutionMode.REBUILD) return new Position(0, true);

            return FromSequence.startAt(capture(name, database), name, database);
        }

        long capture(ShardName name, EventDatabase database) {
            return EventRangeMarks.captureBackfillCeiling(database, name, backfillName);
        }
    }

    private record FromTime(String databaseIdentifier, Instant eventFloorTime) implements PositionStrategy {
        @Override
        public Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database) {
            long floor = rebuildFloor(name, database);
            if (mode == ShardExecutionMode.REBUILD) return new Position(floor, true);

            long current = database.projectionProgressFor(name);
            return current >= floor ? new Position(current, false) : new Position(floor, true);
        }

        @Override
        public long rebuildFloor(ShardName name, EventDatabase database) {
            var floor = database.findEventStoreFloorAtTime(eventFloorTime);
            return floor != null ? floor : 0;
        }
    }

    private record FromPresent(String databaseIdentifier) implements PositionStrategy {
        @Override
        public Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database) {
            return new Position(highWaterMark, true);
        }
    }

    private static final class CatchUp implements PositionStrategy {
        static final CatchUp INSTANCE = new CatchUp();

        @Override public String databaseIdentifier() { return null; }

        @Override
        public Position determineStartingPosition(long highWaterMark, ShardName name, ShardExecutionMode mode, EventDatabase database) {
            // no point in reading the database for a rebuild
            return mode == ShardExecutionMode.CONTINUOUS
                ? new Position(database.projectionProgressFor(name), false)
                : new Position(0, true);
        }
    }
}
