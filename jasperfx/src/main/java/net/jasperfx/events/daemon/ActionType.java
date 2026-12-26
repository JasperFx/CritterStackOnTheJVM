package net.jasperfx.events.daemon;

/** What a projection decided to do with one aggregate after applying a slice. JasperFx's {@code ActionType}. */
public enum ActionType {
    STORE,
    DELETE,
    UN_DELETE_AND_STORE,
    NOTHING,
    HARD_DELETE,
    STORE_THEN_SOFT_DELETE
}
