package net.jasperfx.events;

/** How much metadata an append fills in before it reaches the database. JasperFx's {@code EventAppendMode}. */
public enum EventAppendMode {
    /** Versions, sequences and timestamps are all known before the append, so inline projections see them. */
    RICH,
    /** Leaner: sequences and timestamps come from the database server. */
    QUICK,
    /** Like {@link #QUICK}, but timestamps come from the registry's clock, so they can be overridden. */
    QUICK_WITH_SERVER_TIMESTAMPS
}
