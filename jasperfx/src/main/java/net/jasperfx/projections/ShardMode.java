package net.jasperfx.projections;

/**
 * Whether the shard that published a {@link ShardState} was running normally or rebuilding. JasperFx's
 * {@code ShardMode}.
 */
public enum ShardMode {
    /**
     * Unknown: the default for a stored progression row that predates the mode being recorded. Not published by
     * a running agent.
     */
    NONE("none"),
    /**
     * Running normally, catching up or following the high-water mark: the sequence on the state is to be read
     * against the mark, as lag.
     */
    CONTINUOUS("continuous"),
    /** Rebuilding: the sequence on the state is progress toward the rebuild's ceiling, not lag. */
    REBUILDING("rebuilding");

    private final String dotNetName;

    ShardMode(String dotNetName) {
        this.dotNetName = dotNetName;
    }

    /** The name .NET gives this value. */
    public String dotNetName() { return dotNetName; }
}
