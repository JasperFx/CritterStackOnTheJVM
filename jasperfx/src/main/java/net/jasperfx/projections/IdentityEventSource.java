package net.jasperfx.projections;

/** Where the events of one identity are read from. */
public enum IdentityEventSource {
    STREAM("Stream"),
    TAG("Tag"),
    SLICE_INDEX("SliceIndex"),
    SCAN("Scan");

    private final String dotNetName;

    IdentityEventSource(String dotNetName) {
        this.dotNetName = dotNetName;
    }

    public String dotNetName() { return dotNetName; }
}
