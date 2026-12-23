package net.jasperfx.documents;

/**
 * One document removed by a committed unit of work, named by its type and its id: JasperFx's
 * {@code IDocumentDeletion}. A deletion by id never loaded the document, so a change set reports deletions as these
 * and not as document instances.
 */
public interface DocumentDeletion {
    /** The type of the document that was deleted. */
    Class<?> documentType();

    /** Its id, as the document's id member holds it: the bare value, or the type that wraps it. */
    Object id();
}
