package net.jasperfx.documents;

/**
 * What a store-agnostic listener may do with the session that committed: JasperFx's
 * {@code IDocumentSessionOperations}. Today that is saving and registering a listener; the document write operations
 * ({@code store}, {@code delete}) join it with document storage.
 */
public interface DocumentSessionOperations {
    /** Write everything queued on the session in one unit of work. */
    void saveChanges();

    /**
     * Register {@code listener} on this session. A session that cannot fire it refuses it here, so that a before-save
     * or after-commit hook is never accepted and then never called.
     */
    default void addSaveListener(DocumentSaveListener listener) {
        throw new UnsupportedOperationException(getClass().getName() + " does not take save listeners");
    }
}
