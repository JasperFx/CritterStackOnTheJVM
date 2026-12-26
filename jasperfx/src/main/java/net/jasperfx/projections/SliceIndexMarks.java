package net.jasperfx.projections;

/** The keys of the marks a slice index keeps. JasperFx's {@code SliceIndexMarks}; the text is stored. */
public final class SliceIndexMarks {
    private SliceIndexMarks() {
    }

    /** {@code slice-index:{projection}:{version}}. */
    public static String keyFor(String projectionName, int version) {
        return "slice-index:" + projectionName + ":" + version;
    }

    public static String keyFor(ShardName shard) {
        return keyFor(shard.name(), shard.version());
    }
}
