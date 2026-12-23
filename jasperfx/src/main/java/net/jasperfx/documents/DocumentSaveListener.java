package net.jasperfx.documents;

/**
 * A {@link DocumentCommitListener} that is also told before the unit of work is written: JasperFx's
 * {@code IDocumentSaveListener}. Before-save runs once per {@code saveChanges()} that has something to write, before
 * anything is sent; it may queue more work on the session, and an exception it throws stops the save.
 */
public interface DocumentSaveListener extends DocumentCommitListener {
    void beforeSaveChanges(DocumentSessionOperations session);
}
