package net.jasperfx.marten;

/**
 * Hooks around a session's {@code saveChanges()}: Marten's {@code IDocumentSessionListener}. Registered for every
 * session of a store ({@code StoreOptions.Builder.listener}) or for one session ({@code SessionOptions.Builder.listener},
 * {@code DocumentSession.getListeners()}); the store's listeners run first, each group in the order it was added.
 *
 * <p>Implement only what you need: every method has a no-op default. Later callbacks are new default methods, never
 * new parameters on these.
 */
public interface DocumentSessionListener {
    /**
     * Before anything is written, once per {@code saveChanges()} that has pending work. The listener may queue more
     * work on {@code session}. An exception stops the save: nothing is sent and the pending work is kept.
     */
    default void beforeSaveChanges(DocumentSession session) { }

    /**
     * After the unit of work committed, with what it wrote. Never called after a failed or rolled-back save, and
     * never when there was nothing to save. Under a transaction the session does not own (the command pipeline's, a
     * Spring-managed one) it runs after that transaction's real commit.
     */
    default void afterCommit(DocumentSession session, ChangeSet commit) { }

    /**
     * A document was read from the database by a session's {@code load}, {@code loadMany} or batch: Marten's
     * {@code DocumentLoaded}. Not called for a document the session's identity map answered. Query sessions call it
     * too. {@code id} is the id as the document's member holds it.
     */
    default void documentLoaded(Object id, Object document) { }

    /**
     * A document was handed to {@code store}, {@code insert} or {@code update}, after its id was assigned and before
     * anything is written: Marten's {@code DocumentAddedForStorage}.
     */
    default void documentAddedForStorage(Object id, Object document) { }
}
