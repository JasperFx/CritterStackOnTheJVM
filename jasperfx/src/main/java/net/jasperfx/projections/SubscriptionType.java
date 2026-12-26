package net.jasperfx.projections;

/** What kind of thing a shard runs. JasperFx's {@code SubscriptionType}; {@link #dotNetName()} is what a monitor shows. */
public enum SubscriptionType {
    SINGLE_STREAM_PROJECTION("SingleStreamProjection"),
    MULTI_STREAM_PROJECTION("MultiStreamProjection"),
    SUBSCRIPTION("Subscription"),
    FLAT_TABLE_PROJECTION("FlatTableProjection"),
    EVENT_PROJECTION("EventProjection"),
    COMPOSITE_PROJECTION("CompositeProjection");

    private final String dotNetName;

    SubscriptionType(String dotNetName) {
        this.dotNetName = dotNetName;
    }

    /** The name of the constant in .NET. */
    public String dotNetName() { return dotNetName; }
}
