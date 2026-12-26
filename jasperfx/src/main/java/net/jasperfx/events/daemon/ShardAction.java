package net.jasperfx.events.daemon;

/**
 * What a published {@link net.jasperfx.projections.ShardState} reports. JasperFx's {@code ShardAction}, in its
 * order.
 */
public enum ShardAction {
    /** The shard advanced its position. */
    UPDATED("Updated"),
    /** The shard started. */
    STARTED("Started"),
    /** The shard stopped. */
    STOPPED("Stopped"),
    /** The shard was paused, usually after a failure. */
    PAUSED("Paused"),
    /** The high-water mark stepped over a gap in the sequence. */
    SKIPPED("Skipped"),
    /** The shard failed. */
    FAULTED("Faulted"),
    /** The shard was restarted. */
    RESTARTED("Restarted"),
    /** The shard parked one or more identities and went on. */
    PARKED("Parked"),
    /** A parked identity was replayed or dismissed. */
    UNPARKED("Unparked");

    private final String dotNetName;

    ShardAction(String dotNetName) {
        this.dotNetName = dotNetName;
    }

    /** The name .NET gives this value, which is what a monitor shared with .NET services reads. */
    public String dotNetName() { return dotNetName; }
}
