package net.jasperfx.events;

/**
 * An append to a stream that is archived: JasperFx's {@code ArchivedStreamException}, which the store raises for
 * the append function's own refusal ({@code MT001}). Nothing of the save is written. Not a
 * {@link net.jasperfx.ConcurrencyException}, as in JasperFx: trying again would fail again.
 */
public class ArchivedStreamException extends RuntimeException {
    private final Object id;

    public ArchivedStreamException(Object id, Throwable cause) {
        super("Event stream '" + id + "' is archived and cannot be appended to. Reopen it where it was archived, or start a new stream.", cause);
        this.id = id;
    }

    /** The stream's id or key. */
    public Object id() { return id; }
}
