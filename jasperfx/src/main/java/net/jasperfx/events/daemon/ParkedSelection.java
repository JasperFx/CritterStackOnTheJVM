package net.jasperfx.events.daemon;

/**
 * Which parked identities of a shard an action takes: all of them, or the oldest few.
 *
 * @param oldest how many of the oldest; null for all
 */
public record ParkedSelection(Integer oldest) {
    private static final ParkedSelection ALL = new ParkedSelection(null);

    public ParkedSelection {
        if (oldest != null && oldest < 1) throw new IllegalArgumentException("count must be at least 1, but was " + oldest);
    }

    public static ParkedSelection all() { return ALL; }

    public static ParkedSelection oldestFirst(int count) {
        return new ParkedSelection(count);
    }
}
