package net.jasperfx;

/**
 * A write was refused by an optimistic concurrency check, such as a stale document version or revision or an
 * unexpected stream version: JasperFx's {@code ConcurrencyException}. The event store's
 * {@link net.jasperfx.events.EventStreamUnexpectedMaxEventIdException} and
 * {@link net.jasperfx.events.StreamLockedException} derive from it, so catching this type catches every such
 * conflict, each of which a caller may retry.
 *
 * <p>{@link #getDocumentType()} and {@link #getId()} are set when a document's version or revision guard, or a
 * stream's version, raised it. A message of this type names the type and the id, and never a bound value of a
 * document.
 */
public class ConcurrencyException extends RuntimeException {
    private final Class<?> documentType;
    private final Object id;

    public ConcurrencyException(String message, Class<?> documentType, Object id) {
        this(message, documentType, id, null);
    }

    /** With what the database said, kept as the cause. */
    public ConcurrencyException(String message, Class<?> documentType, Object id, Throwable cause) {
        super(message, cause);
        this.documentType = documentType;
        this.id = id;
    }

    public ConcurrencyException(String message) {
        this(message, null, null, null);
    }

    public ConcurrencyException(String message, Throwable cause) {
        this(message, null, null, cause);
    }

    /** JasperFx's message: {@code Optimistic concurrency check failed for <type> #<id>}. */
    public ConcurrencyException(Class<?> documentType, Object id) {
        this("Optimistic concurrency check failed for " + documentType.getName() + " #" + id, documentType, id, null);
    }

    /** The document or aggregate type the check was made for, or null. */
    public Class<?> getDocumentType() { return documentType; }

    /** The id of the document or the stream the check was made for, or null. */
    public Object getId() { return id; }
}
