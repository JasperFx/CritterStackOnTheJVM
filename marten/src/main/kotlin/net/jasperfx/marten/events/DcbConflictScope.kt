package net.jasperfx.marten.events

/**
 * What makes a later append conflict with a boundary that was read by its tags: Marten's `DcbConflictScope`
 * (`events.dcbConflictScope`). It decides which rows of `mt_dcb_tag_version` a save moves and a boundary checks, so a
 * .NET store on the same schema has the same one.
 */
enum class DcbConflictScope {
    /**
     * Any event with a tag the boundary read conflicts, whatever its type. One version per tag value. Marten's
     * behavior before 10.
     */
    TAG_VALUE,

    /**
     * Conflicts are [TAG_VALUE]'s, and every save records the versions [TAG_VALUE_AND_EVENT_TYPE] checks too. The
     * step between the two for an application whose processes are upgraded one after another: every process records
     * them before the first one checks them.
     */
    TAG_VALUE_RECORDING_EVENT_TYPES,

    /**
     * A condition that names event types conflicts only with events of those types, and one that names none with any
     * event of its tag. Marten 10's default, and this store's.
     */
    TAG_VALUE_AND_EVENT_TYPE;

    /** Whether a save records a version per tag value and event type beside the one per tag value. */
    internal val recordsEventTypes: Boolean get() = this != TAG_VALUE
}
