package net.jasperfx.projections;

/**
 * How a projection can find the events of one identity, from the cheapest way to none. The names are JasperFx's
 * ({@link #dotNetName()}), as monitoring shows them.
 */
public enum IdentityAccessClass {
    /** The identity is a stream: its events are the stream's. */
    SINGLE_STREAM("SingleStream"),
    /** Every grouping rule takes the identity from the event's stream. */
    STREAM("Stream"),
    /** Every grouping rule takes the identity from the stream or from a tag. */
    TAG("Tag"),
    /** The slice index records which identities each event went to. */
    SLICE_INDEX("SliceIndex"),
    /** Only a scan of the events finds an identity's events. */
    SCAN_ONLY("ScanOnly"),
    /** The projection has no identities to find events for. */
    NOT_SUPPORTED("NotSupported");

    private final String dotNetName;

    IdentityAccessClass(String dotNetName) {
        this.dotNetName = dotNetName;
    }

    public String dotNetName() { return dotNetName; }
}
