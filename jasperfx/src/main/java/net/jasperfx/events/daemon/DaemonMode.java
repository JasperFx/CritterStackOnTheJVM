package net.jasperfx.events.daemon;

/**
 * How the asynchronous daemon is hosted. JasperFx's {@code DaemonMode}.
 *
 * <p>The JVM port runs {@link #SOLO} and {@link #HOT_COLD} only: there is no distribution of shards across
 * nodes. {@link #EXTERNALLY_MANAGED} is kept as a value so that settings written for .NET read the same; a host
 * that would need it is a later node's.
 */
public enum DaemonMode {
    /** No daemon is started. The default. */
    DISABLED,
    /** The daemon runs in this process and assumes it is the only one. */
    SOLO,
    /** Every node starts a daemon, and the one that holds the lock runs the shards. */
    HOT_COLD,
    /** Something outside the store decides which shards run where. */
    EXTERNALLY_MANAGED
}
