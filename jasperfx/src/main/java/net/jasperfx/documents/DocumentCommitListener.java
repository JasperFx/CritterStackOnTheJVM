package net.jasperfx.documents;

/**
 * Told after a session's unit of work committed: JasperFx's {@code IDocumentCommitListener}. Store-agnostic: it sees
 * the session and the documents written, and nothing of the store that wrote them.
 *
 * <p>It runs after the commit, never after a rollback and never when there was nothing to save. An exception it throws
 * reaches the caller of {@code saveChanges()}, but the commit stands.
 */
@FunctionalInterface
public interface DocumentCommitListener {
    void afterCommit(DocumentSessionOperations session, DocumentChangeSet commit);
}
