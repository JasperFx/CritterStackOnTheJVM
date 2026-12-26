package net.jasperfx.events.daemon;

import java.util.Objects;

/**
 * What a shard does with an event it cannot apply, cannot read or does not know. JasperFx's
 * {@code ErrorHandlingOptions}, with its defaults.
 *
 * <p>A new instance pauses on every failure, which is what a rebuild keeps. The options of a continuous run are
 * {@link #forContinuousRuns()} in JasperFx (skip all three), and Marten 10 changes the two actions of those to
 * {@link ProjectionErrorAction#PARK}; the store that owns the options sets its own defaults.
 *
 * <p>A systemic database failure is never skipped or parked: an exception that would fail every event the same
 * way pauses the shard. That rule belongs to the code that runs a shard.
 */
public final class ErrorHandlingOptions {
    private ProjectionErrorAction applyErrors = ProjectionErrorAction.PAUSE;
    private ProjectionErrorAction serializationErrors = ProjectionErrorAction.PAUSE;
    private boolean skipUnknownEvents;
    private int maxParkedIdentitiesPerShard = 1000;
    private int parkedTripMinimum = 20;
    private double parkedTripFraction = 0.5;
    private int parkedReplayBatchSize = 10;

    /**
     * JasperFx's options for a continuous run ({@code ProjectionGraph.Errors}): apply errors, serialization errors
     * and unknown events are all skipped.
     */
    public static ErrorHandlingOptions forContinuousRuns() {
        return new ErrorHandlingOptions().skipApplyErrors(true).skipSerializationErrors(true).skipUnknownEvents(true);
    }

    /** What the shard does when projection code fails on an event. {@link ProjectionErrorAction#PAUSE} by default. */
    public ProjectionErrorAction applyErrors() { return applyErrors; }

    public ErrorHandlingOptions applyErrors(ProjectionErrorAction action) {
        this.applyErrors = Objects.requireNonNull(action, "action");
        return this;
    }

    /**
     * What the shard does when the store cannot deserialize an event. {@link ProjectionErrorAction#PAUSE} by
     * default. {@link ProjectionErrorAction#PARK} parks the event's stream for a single-stream aggregation and
     * pauses everywhere else.
     */
    public ProjectionErrorAction serializationErrors() { return serializationErrors; }

    public ErrorHandlingOptions serializationErrors(ProjectionErrorAction action) {
        this.serializationErrors = Objects.requireNonNull(action, "action");
        return this;
    }

    /** The older spelling of {@link #applyErrors()}: true when it is {@link ProjectionErrorAction#SKIP}. */
    public boolean skipApplyErrors() { return applyErrors == ProjectionErrorAction.SKIP; }

    /** True sets {@link #applyErrors()} to skip, false to pause. */
    public ErrorHandlingOptions skipApplyErrors(boolean skip) {
        this.applyErrors = skip ? ProjectionErrorAction.SKIP : ProjectionErrorAction.PAUSE;
        return this;
    }

    /** The older spelling of {@link #serializationErrors()}: true when it is {@link ProjectionErrorAction#SKIP}. */
    public boolean skipSerializationErrors() { return serializationErrors == ProjectionErrorAction.SKIP; }

    /** True sets {@link #serializationErrors()} to skip, false to pause. */
    public ErrorHandlingOptions skipSerializationErrors(boolean skip) {
        this.serializationErrors = skip ? ProjectionErrorAction.SKIP : ProjectionErrorAction.PAUSE;
        return this;
    }

    /** Whether an event of a type the store does not know is skipped when events are loaded. False by default. */
    public boolean skipUnknownEvents() { return skipUnknownEvents; }

    public ErrorHandlingOptions skipUnknownEvents(boolean skip) {
        this.skipUnknownEvents = skip;
        return this;
    }

    /**
     * The most identities one shard may hold parked. A batch that would park past it does not commit: the shard
     * pauses with {@link ShardFailureCategory#PARKED_LIMIT_REACHED}. 1,000 by default.
     */
    public int maxParkedIdentitiesPerShard() { return maxParkedIdentitiesPerShard; }

    public ErrorHandlingOptions maxParkedIdentitiesPerShard(int value) {
        this.maxParkedIdentitiesPerShard = value;
        return this;
    }

    /**
     * The systemic-failure trip: when one batch would park more than {@link #parkedTripFraction()} of its
     * identities, and at least this many, the shard pauses instead of parking them. 20 by default.
     */
    public int parkedTripMinimum() { return parkedTripMinimum; }

    public ErrorHandlingOptions parkedTripMinimum(int value) {
        this.parkedTripMinimum = value;
        return this;
    }

    /** The share of a batch's identities that has to fail before the trip pauses the shard. 0.5 by default. */
    public double parkedTripFraction() { return parkedTripFraction; }

    public ErrorHandlingOptions parkedTripFraction(double value) {
        this.parkedTripFraction = value;
        return this;
    }

    /** The most parked identities a replay binds to one batch of the shard. 10 by default. */
    public int parkedReplayBatchSize() { return parkedReplayBatchSize; }

    public ErrorHandlingOptions parkedReplayBatchSize(int value) {
        this.parkedReplayBatchSize = value;
        return this;
    }
}
